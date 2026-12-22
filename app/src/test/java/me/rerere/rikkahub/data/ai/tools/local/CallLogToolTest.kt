package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLogToolTest {

    // Success path requires the CallLog ContentProvider + READ_CALL_LOG permission, so it is
    // covered by instrumented tests. Input validation and the structured unknown-type error
    // envelope are pure and are asserted directly here rather than relying on Android stub
    // exceptions from PermissionHelper.

    @Test
    fun `unknown call type resolves to structured error envelope`() {
        val filter = resolveCallLogTypeFilter("foo")
        assertTrue("unknown type must be rejected: $filter", filter is CallLogTypeFilter.Invalid)
        val payload = (filter as CallLogTypeFilter.Invalid).payload
        val json = Json.parseToJsonElement(payload).jsonObject
        assertEquals("unknown call type: foo", json["error"]?.jsonPrimitive?.content)
        assertFalse("error envelope must not include calls", json.containsKey("calls"))
        assertEquals(1, json.size)
    }

    @Test
    fun `known and omitted call types resolve to call log filters`() {
        val incoming = resolveCallLogTypeFilter("incoming")
        val outgoing = resolveCallLogTypeFilter("outgoing")
        val missed = resolveCallLogTypeFilter("missed")

        assertTrue(incoming is CallLogTypeFilter.Parsed)
        assertTrue(outgoing is CallLogTypeFilter.Parsed)
        assertTrue(missed is CallLogTypeFilter.Parsed)
        assertEquals(android.provider.CallLog.Calls.INCOMING_TYPE, (incoming as CallLogTypeFilter.Parsed).typeInt)
        assertEquals(android.provider.CallLog.Calls.OUTGOING_TYPE, (outgoing as CallLogTypeFilter.Parsed).typeInt)
        assertEquals(android.provider.CallLog.Calls.MISSED_TYPE, (missed as CallLogTypeFilter.Parsed).typeInt)

        val omitted = resolveCallLogTypeFilter(null)
        assertTrue(omitted is CallLogTypeFilter.Parsed)
        assertNull("omitted type must not filter", (omitted as CallLogTypeFilter.Parsed).typeInt)

        // Type matching is case-sensitive in the tool contract.
        assertTrue(resolveCallLogTypeFilter("Incoming") is CallLogTypeFilter.Invalid)
    }
}
