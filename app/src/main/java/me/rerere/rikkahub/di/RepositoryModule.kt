package me.rerere.rikkahub.di

import android.content.Context
import android.os.Environment
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiStateStore
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import org.koin.dsl.module
import java.io.File

val repositoryModule = module {
    single {
        SearchIndexMaintenance(
            context = get(),
            database = get<me.rerere.rikkahub.data.db.AppDatabase>(),
            messageFtsManager = get(),
            conversationDAO = get(),
            messageNodeDAO = get(),
            favoriteDAO = get(),
            appScope = get(),
        )
    }

    single {
        val context = get<Context>()
        ConversationRepository(
            conversationDAO = get(),
            conversationCompactionDAO = get(),
            messageNodeDAO = get(),
            favoriteDAO = get(),
            database = get<me.rerere.rikkahub.data.db.AppDatabase>(),
            filesManager = get(),
            messageFtsManager = get(),
            searchIndexMaintenance = get(),
            draftStore = get<me.rerere.rikkahub.data.files.ChatDraftStore>(),
            taskArtifactRepository = get(),
            taskSessionRepository = get(),
            removeWidgetState = { conversation, message ->
                RikkaUiStateStore.getInstance(context).removeOwner(conversation, message)
            },
        )
    }

    single {
        FolderRepository(
            folderDAO = get(),
            conversationDAO = get(),
            database = get<me.rerere.rikkahub.data.db.AppDatabase>(),
        )
    }

    single {
        MemoryRepository(
            memoryDAO = get(),
            messageFtsManager = get(),
            database = get<me.rerere.rikkahub.data.db.AppDatabase>(),
            searchIndexMaintenance = get(),
        )
    }

    single {
        TaskSessionRepository(
            dao = get(),
            messageFtsManager = get(),
            agentRunDao = get(),
            conversationDao = get(),
            agentRunRepository = get(),
            searchIndexMaintenance = get(),
            webTaskDao = get(),
        )
    }

    single {
        TaskArtifactRepository(
            dao = get(),
            managedArtifactsRoot = java.io.File(get<android.content.Context>().filesDir, "task_artifacts"),
            messageFtsManager = get(),
            searchIndexMaintenance = get(),
        )
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        @Suppress("DEPRECATION") // Environment.getExternalStorageDirectory() is deprecated but
        // is the only raw-path API for the shared-storage root; proot binds need a real
        // filesystem path (not a content URI). ProotShellRunner guards on source.exists().
        val sdcardDir = Environment.getExternalStorageDirectory()
        val appContext = context.applicationContext ?: context
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                rootfsPatchOptionsProvider = {
                    me.rerere.workspace.RootfsPatchOptions(
                        nameservers = me.rerere.rikkahub.data.network.activeNetworkDnsServers(appContext),
                    )
                },
            ),
            // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析, 避免两处漂移
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                    trustedAnchorRoot = context.filesDir,
                    anchorRelativePath = FileFolders.SKILLS,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                    trustedAnchorRoot = context.filesDir,
                    anchorRelativePath = FileFolders.TOOL_OUTPUTS,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                    trustedAnchorRoot = context.filesDir,
                    anchorRelativePath = FileFolders.UPLOAD,
                ),
            ),
            // per-workspace 的 /sdcard 绑定源; 未挂载模式的 workspace 不追加绑定
            sdcardDir = sdcardDir,
        )
    }

    single {
        RootfsInstaller(get())
    }

    single {
        me.rerere.rikkahub.data.preferences.WorkspaceSharedDirPreferences(get())
    }

    single {
        WorkspaceRepository(get(), get(), get(), get(), get(), get())
    }

    single {
        FilesManager(
            context = get(),
            repository = get(),
            appScope = get(),
            webFileOwnershipStore = me.rerere.rikkahub.data.files.SharedPrefsWebFileOwnershipStore(get()),
        )
    }

    single {
        ChatDraftStore(get(), get())
    }

    single {
        SkillManager(get(), get())
    }
}
