package me.rerere.rikkahub.web

import android.content.Context
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import me.rerere.rikkahub.data.bot.CoreMemoryStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.WebAuthTokenRequest
import me.rerere.rikkahub.web.dto.WebAuthTokenResponse
import me.rerere.rikkahub.web.routes.aiIconRoutes
import me.rerere.rikkahub.web.routes.assetsRoutes
import me.rerere.rikkahub.web.routes.botRoutes
import me.rerere.rikkahub.web.routes.conversationRoutes
import me.rerere.rikkahub.web.routes.eventsRoutes
import me.rerere.rikkahub.web.routes.filesRoutes
import me.rerere.rikkahub.web.routes.folderRoutes
import me.rerere.rikkahub.web.routes.settingsRoutes

/**
 * Configure Web API for the Ktor application.
 * This should be called from app module when starting the web server.
 *
 * Example usage:
 * ```
 * startWebServer(port = 8080) {
 *     configureWebApi(context, chatService, conversationRepo, folderRepo, settingsStore, filesManager, ...)
 * }
 * ```
 */
fun Application.configureWebApi(
    context: Context,
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    taskSessionRepository: TaskSessionRepository? = null,
    taskArtifactRepository: TaskArtifactRepository? = null,
    coreMemoryStore: CoreMemoryStore? = null,
) {
    install(ContentNegotiation) {
        json(JsonInstant)
    }

    installWebStatusPages()

    val webAuth = WebAuth(
        settingsStore = settingsStore,
        secretStore = SharedPrefsWebAuthSecretStore(context),
    )
    val authRateLimiter = WebAuthRateLimiter()

    val webAccess = createRouteScopedPlugin("WebAccess") {
        onCall { call ->
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.webAccessError(webAuth)?.let { throw it }
        }
    }

    routing {
        route("/api") {
            post("/auth/token") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val access = settingsStore.readWebAccess()
                if (!access.enabled) {
                    throw BadRequestException("JWT auth is disabled")
                }
                val accessPassword = access.password
                if (accessPassword.isBlank()) {
                    throw BadRequestException("Access password is not configured")
                }

                val rateLimitKey = call.request.origin.remoteHost
                authRateLimiter.retryAfterSeconds(rateLimitKey)?.let { retryAfter ->
                    throw TooManyRequestsException("Too many authentication attempts", retryAfter)
                }

                val request = call.receive<WebAuthTokenRequest>()
                if (!secureEquals(request.password, accessPassword)) {
                    authRateLimiter.recordFailure(rateLimitKey)
                    throw UnauthorizedException("Invalid password")
                }
                authRateLimiter.recordSuccess(rateLimitKey)

                val (token, expiresAt) = webAuth.createToken(accessPassword)
                webAuth.setSessionCookie(call, token)
                call.respond(
                    HttpStatusCode.OK,
                    WebAuthTokenResponse(
                        token = token,
                        expiresAt = expiresAt
                    )
                )
            }

            aiIconRoutes(context)

            // Logout must also work with only the HttpOnly session cookie (no/expired local
            // bearer token) and always clears that cookie. Secret rotation still requires a
            // valid bearer or a same-origin cookie-authenticated request.
            post("/auth/logout") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val access = settingsStore.readWebAccess()
                if (webAuth.shouldRotateSecretOnLogout(access.enabled, access.password, call)) {
                    webAuth.rotateSecret()
                }
                webAuth.clearSessionCookie(call)
                call.respond(HttpStatusCode.OK, mapOf("status" to "logged_out"))
            }

            createChild(object : RouteSelector() {
                override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) =
                    RouteSelectorEvaluation.Transparent
            }).apply {
                // Every protected request uses the current persisted policy, including while
                // an already running server switches from open access to JWT.
                install(webAccess)

                conversationRoutes(
                    chatService = chatService,
                    conversationRepo = conversationRepo,
                    folderRepo = folderRepo,
                    settingsStore = settingsStore,
                    webAuth = webAuth,
                    taskSessionRepository = taskSessionRepository,
                )
                folderRoutes(chatService, folderRepo, settingsStore)
                eventsRoutes(chatService, conversationRepo, folderRepo, settingsStore, webAuth)
                settingsRoutes(settingsStore)
                filesRoutes(
                    filesManager = filesManager,
                    context = context,
                    conversationRepo = conversationRepo,
                    settingsStore = settingsStore,
                )
                assetsRoutes(context)
                botRoutes(
                    settingsStore = settingsStore,
                    taskSessionRepository = taskSessionRepository,
                    taskArtifactRepository = taskArtifactRepository,
                    coreMemoryStore = coreMemoryStore,
                    conversationRepo = conversationRepo,
                )
            }
        }
    }
}

internal fun Application.installWebStatusPages() {
    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(status, ErrorResponse("Not Found", status.value))
        }
        exception<ApiException> { call, cause ->
            if (cause is TooManyRequestsException) {
                call.response.header("Retry-After", cause.retryAfterSeconds.toString())
            }
            call.respond(cause.status, ErrorResponse(cause.message, cause.status.value))
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(cause.message ?: "Internal server error", 500)
            )
        }
    }
}

internal suspend fun ApplicationCall.webAccessError(webAuth: WebAuth): ApiException? =
    webAuth.accessError(this)
