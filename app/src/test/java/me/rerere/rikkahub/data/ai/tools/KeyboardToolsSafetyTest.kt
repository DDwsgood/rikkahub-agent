package me.rerere.rikkahub.data.ai.tools

import android.text.InputType
import android.view.KeyEvent
import dev.patrickgold.florisboard.api.EditorInfoBundle
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.keyboard.KeyboardApi
import me.rerere.rikkahub.data.keyboard.KeyboardApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardToolsSafetyTest {

    private class FakeKeyboardApi(
        var editorInfo: EditorInfoBundle? = null,
        var currentText: String = "hello",
    ) : KeyboardApi {
        var typeTextCalls = 0
        var pressKeyCalls = 0
        var deleteCalls = 0
        var clearCalls = 0
        var setCursorCalls = 0
        var selectRangeCalls = 0
        var getCurrentTextCalls = 0
        var getSelectedTextCalls = 0
        var getEditorInfoCalls = 0

        override suspend fun typeText(text: String): KeyboardApiClient.Result<Unit> {
            typeTextCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun pressKey(keyCode: Int): KeyboardApiClient.Result<Unit> {
            pressKeyCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun deleteChars(count: Int): KeyboardApiClient.Result<Unit> {
            deleteCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun clearField(): KeyboardApiClient.Result<Unit> {
            clearCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun setCursorPosition(pos: Int): KeyboardApiClient.Result<Unit> {
            setCursorCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun selectRange(start: Int, end: Int): KeyboardApiClient.Result<Unit> {
            selectRangeCalls++
            return KeyboardApiClient.Result.Ok(Unit)
        }

        override suspend fun getCurrentText(): KeyboardApiClient.Result<String?> {
            getCurrentTextCalls++
            return KeyboardApiClient.Result.Ok(currentText)
        }

        override suspend fun getSelectedText(): KeyboardApiClient.Result<String?> {
            getSelectedTextCalls++
            return KeyboardApiClient.Result.Ok("")
        }

        override suspend fun getEditorInfo(): KeyboardApiClient.Result<EditorInfoBundle?> {
            getEditorInfoCalls++
            return KeyboardApiClient.Result.Ok(editorInfo)
        }

        fun assertNoMutations() {
            assertEquals(0, typeTextCalls)
            assertEquals(0, pressKeyCalls)
            assertEquals(0, deleteCalls)
            assertEquals(0, clearCalls)
            assertEquals(0, setCursorCalls)
            assertEquals(0, selectRangeCalls)
            assertEquals(0, getCurrentTextCalls)
        }
    }

    private fun editorInfo(
        packageName: String? = "com.example.app",
        hint: String? = "Search",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        isPassword: Boolean = false,
    ) = EditorInfoBundle(
        packageName = packageName,
        fieldHint = hint,
        inputType = inputType,
        imeOptions = 0,
        isPassword = isPassword,
        isMultiLine = false,
        selectionStart = 0,
        selectionEnd = 0,
    )

    private fun exec(tool: Tool, args: String): JsonObject = runBlocking {
        val parts = tool.execute(Json.parseToJsonElement(args))
        val text = (parts.single() as UIMessagePart.Text).text
        Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `keyboard_type blocked on protected package does not type and envelope leaks no field data`() {
        val fake = FakeKeyboardApi(editorInfo("com.icbc", "Search hunter2-secret"))
        val json = exec(keyboardTypeTool(fake), """{"text":"hunter2-input"}""")
        assertEquals("screen_safety_blocked", json["error"]?.jsonPrimitive?.content)
        assertEquals("protected_app", json["reason"]?.jsonPrimitive?.content)
        assertEquals("banking", json["category"]?.jsonPrimitive?.content)
        fake.assertNoMutations()
        assertFalse(json.toString().contains("hunter2"))
    }

    @Test
    fun `keyboard tools blocked on password or sensitive hint field do not mutate or leak hint`() {
        val password = FakeKeyboardApi(
            editorInfo(
                packageName = "com.example.app",
                hint = "Password",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                isPassword = true,
            )
        )
        val passwordJson = exec(keyboardTypeTool(password), """{"text":"secret-pass"}""")
        assertEquals("screen_safety_blocked", passwordJson["error"]?.jsonPrimitive?.content)
        assertEquals("protected_field", passwordJson["reason"]?.jsonPrimitive?.content)
        assertEquals("password_field", passwordJson["category"]?.jsonPrimitive?.content)
        password.assertNoMutations()
        assertFalse(passwordJson.toString().contains("secret-pass"))

        val hintSecret = "Enter password hunter2"
        val sensitiveHint = FakeKeyboardApi(editorInfo("com.example.app", hintSecret))
        val hintJson = exec(keyboardTypeTool(sensitiveHint), """{"text":"hunter2-input"}""")
        assertEquals("screen_safety_blocked", hintJson["error"]?.jsonPrimitive?.content)
        assertEquals("protected_field", hintJson["reason"]?.jsonPrimitive?.content)
        assertEquals("sensitive_hint", hintJson["category"]?.jsonPrimitive?.content)
        sensitiveHint.assertNoMutations()
        assertFalse(hintJson.toString().contains("hunter2"))
    }

    @Test
    fun `all keyboard tools fail closed on protected editor info`() {
        val typeFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val readFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val pressFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val deleteFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val clearFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val infoFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val cursorFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val rangeFake = FakeKeyboardApi(editorInfo("com.icbc"))
        val cases: List<Triple<Tool, String, FakeKeyboardApi>> = listOf(
            Triple(keyboardTypeTool(typeFake), """{"text":"hi"}""", typeFake),
            Triple(keyboardReadFieldTool(readFake), """{}""", readFake),
            Triple(keyboardPressKeyTool(pressFake), """{"key":"enter"}""", pressFake),
            Triple(keyboardDeleteTool(deleteFake), """{"count":2}""", deleteFake),
            Triple(keyboardClearTool(clearFake), """{}""", clearFake),
            Triple(keyboardEditorInfoTool(infoFake), """{}""", infoFake),
            Triple(keyboardSetCursorTool(cursorFake), """{"pos":1}""", cursorFake),
            Triple(keyboardSelectRangeTool(rangeFake), """{"start":0,"end":2}""", rangeFake),
        )
        cases.forEach { (tool, args, fake) ->
            val json = exec(tool, args)
            assertEquals("${tool.name} must be blocked", "screen_safety_blocked", json["error"]?.jsonPrimitive?.content)
            assertEquals("${tool.name} reason", "protected_app", json["reason"]?.jsonPrimitive?.content)
            fake.assertNoMutations()
            assertTrue("${tool.name} must not expose editor package beyond block metadata", json["reason"]?.jsonPrimitive?.content == "protected_app")
        }
    }

    @Test
    fun `keyboard_read_field and editor_info do not read on protected package`() {
        val fake = FakeKeyboardApi(editorInfo("com.icbc", "Search"))
        val read = exec(keyboardReadFieldTool(fake), """{}""")
        assertEquals("screen_safety_blocked", read["error"]?.jsonPrimitive?.content)
        fake.assertNoMutations()
        assertEquals(0, fake.getSelectedTextCalls)

        val infoFake = FakeKeyboardApi(editorInfo("com.icbc", "Search"))
        val info = exec(keyboardEditorInfoTool(infoFake), """{}""")
        assertEquals("screen_safety_blocked", info["error"]?.jsonPrimitive?.content)
        infoFake.assertNoMutations()
    }

    @Test
    fun `keyboard config read exception fails closed and missing editor info is unknown foreground`() {
        val fake = FakeKeyboardApi(editorInfo("com.icbc", "Search"))
        val json = exec(
            keyboardTypeTool(fake, screenSafetyConfig = { error("datastore broken") }),
            """{"text":"hi"}""",
        )
        assertEquals("screen_safety_blocked", json["error"]?.jsonPrimitive?.content)
        assertEquals("protected_app", json["reason"]?.jsonPrimitive?.content)
        fake.assertNoMutations()

        val nullInfoFake = FakeKeyboardApi(editorInfo = null)
        val nullInfo = exec(keyboardTypeTool(nullInfoFake), """{"text":"hi"}""")
        assertEquals("screen_safety_blocked", nullInfo["error"]?.jsonPrimitive?.content)
        assertEquals("unknown_foreground", nullInfo["reason"]?.jsonPrimitive?.content)
        nullInfoFake.assertNoMutations()
    }

    @Test
    fun `normal keyboard_type and read_field still work when field is safe`() {
        val fake = FakeKeyboardApi(editorInfo("com.example.app", "Search"), currentText = "hello")
        val typed = exec(keyboardTypeTool(fake), """{"text":"abc"}""")
        assertEquals("true", typed["ok"]?.jsonPrimitive?.content)
        assertEquals("3", typed["typed"]?.jsonPrimitive?.content)
        assertEquals(1, fake.typeTextCalls)

        val read = exec(keyboardReadFieldTool(fake), """{}""")
        assertEquals("true", read["ok"]?.jsonPrimitive?.content)
        assertEquals("hello", read["text"]?.jsonPrimitive?.content)
        assertEquals(1, fake.getCurrentTextCalls)

        val keyFake = FakeKeyboardApi(editorInfo("com.example.app", "Search"))
        val pressed = exec(keyboardPressKeyTool(keyFake), """{"key":"enter"}""")
        assertEquals("true", pressed["ok"]?.jsonPrimitive?.content)
        assertEquals(1, keyFake.pressKeyCalls)
        assertEquals(KeyEvent.KEYCODE_ENTER.toString(), pressed["key_code"]?.jsonPrimitive?.content)
    }
}
