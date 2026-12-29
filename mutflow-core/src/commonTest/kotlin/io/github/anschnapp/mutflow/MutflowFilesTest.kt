package io.github.anschnapp.mutflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// Lives in commonTest so it runs on every target (jvmTest, linuxX64Test, ...).
// Note the plain camelCase test names: Kotlin/Native does not support the
// backtick-with-spaces names used by the older jvmTest suites.
class MutflowFilesTest {

    private val point = DiscoveredPoint(
        pointId = "sample.Calculator_0",
        variantCount = 2,
        sourceLocation = "Calculator.kt:5",
        originalOperator = ">",
        variantOperators = listOf(">=", "<"),
        occurrenceOnLine = 1
    )

    @Test
    fun discoveryJsonContainsAllPointFields() {
        val json = MutflowFiles.buildDiscoveryJson(listOf(point), mapOf("sample.Calculator_0" to 3))

        val expected = "{\"formatVersion\":1,\"points\":[\n" +
            "{\"pointId\":\"sample.Calculator_0\",\"variantCount\":2," +
            "\"sourceLocation\":\"Calculator.kt:5\",\"originalOperator\":\">\"," +
            "\"variantOperators\":[\">=\",\"<\"],\"occurrenceOnLine\":1,\"touchCount\":3}\n" +
            "]}\n"
        assertEquals(expected, json)
    }

    @Test
    fun discoveryJsonWithNoPointsIsEmptyArray() {
        val json = MutflowFiles.buildDiscoveryJson(emptyList(), emptyMap())
        assertEquals("{\"formatVersion\":1,\"points\":[]}\n", json)
    }

    @Test
    fun discoveryJsonSeparatesMultiplePointsWithCommas() {
        val second = point.copy(pointId = "sample.Calculator_1", occurrenceOnLine = 2)
        val json = MutflowFiles.buildDiscoveryJson(listOf(point, second), emptyMap())

        // Untouched points fall back to touchCount 0.
        val expected = "{\"formatVersion\":1,\"points\":[\n" +
            "{\"pointId\":\"sample.Calculator_0\",\"variantCount\":2," +
            "\"sourceLocation\":\"Calculator.kt:5\",\"originalOperator\":\">\"," +
            "\"variantOperators\":[\">=\",\"<\"],\"occurrenceOnLine\":1,\"touchCount\":0},\n" +
            "{\"pointId\":\"sample.Calculator_1\",\"variantCount\":2," +
            "\"sourceLocation\":\"Calculator.kt:5\",\"originalOperator\":\">\"," +
            "\"variantOperators\":[\">=\",\"<\"],\"occurrenceOnLine\":2,\"touchCount\":0}\n" +
            "]}\n"
        assertEquals(expected, json)
    }

    @Test
    fun resultJsonCarriesTouchedAndTimedOutFlags() {
        val json = MutflowFiles.buildResultJson(
            pointId = "sample.Calculator_0",
            variantIndex = 1,
            touched = true,
            timedOut = false
        )
        assertEquals(
            "{\"formatVersion\":1,\"pointId\":\"sample.Calculator_0\"," +
                "\"variantIndex\":1,\"touched\":true,\"timedOut\":false}\n",
            json
        )
    }

    @Test
    fun discoveryJsonRoundTripsThroughParser() {
        val second = point.copy(
            pointId = "sample.Calculator_1",
            sourceLocation = "weird \"name\"\\path.kt:7",
            variantOperators = listOf("<=", "==", "!=")
        )
        val touchCounts = mapOf("sample.Calculator_0" to 3, "sample.Calculator_1" to 1)
        val json = MutflowFiles.buildDiscoveryJson(listOf(point, second), touchCounts)

        val parsed = MutflowFiles.parseDiscoveryJson(json)

        assertEquals(listOf(point, second), parsed.points)
        assertEquals(touchCounts, parsed.touchCounts)
    }

    @Test
    fun emptyDiscoveryJsonRoundTripsThroughParser() {
        val parsed = MutflowFiles.parseDiscoveryJson(
            MutflowFiles.buildDiscoveryJson(emptyList(), emptyMap())
        )
        assertEquals(emptyList(), parsed.points)
        assertEquals(emptyMap(), parsed.touchCounts)
    }

    @Test
    fun resultJsonRoundTripsThroughParser() {
        val json = MutflowFiles.buildResultJson(
            pointId = "sample.Calculator_0",
            variantIndex = 1,
            touched = true,
            timedOut = false
        )
        val parsed = MutflowFiles.parseResultJson(json)
        assertEquals(
            ResultFileContent(
                pointId = "sample.Calculator_0",
                variantIndex = 1,
                touched = true,
                timedOut = false
            ),
            parsed
        )
    }

    @Test
    fun sessionResultsJsonListsEveryRecord() {
        val json = MutflowFiles.buildSessionResultsJson(
            testClass = "sample.CalculatorTest",
            records = listOf(
                MutationRecord("sample.Calculator_0", 0, "(Calculator.kt:5) > → >=", MutationStatus.KILLED, listOf("a", "b")),
                MutationRecord("sample.Calculator_0", 1, "(Calculator.kt:5) > → <", MutationStatus.SURVIVED)
            )
        )

        val expected = "{\"formatVersion\":1,\"testClass\":\"sample.CalculatorTest\",\"mutations\":[\n" +
            "{\"pointId\":\"sample.Calculator_0\",\"variantIndex\":0,\"displayName\":\"(Calculator.kt:5) > → >=\"," +
            "\"status\":\"KILLED\",\"killedBy\":[\"a\",\"b\"]},\n" +
            "{\"pointId\":\"sample.Calculator_0\",\"variantIndex\":1,\"displayName\":\"(Calculator.kt:5) > → <\"," +
            "\"status\":\"SURVIVED\",\"killedBy\":[]}\n" +
            "]}\n"
        assertEquals(expected, json)
    }

    @Test
    fun sessionResultsJsonRoundTripsThroughParser() {
        val records = listOf(
            MutationRecord("sample.Calculator_0", 0, "(Calculator.kt:5) > → >=", MutationStatus.KILLED, listOf("t1")),
            MutationRecord("sample.Calculator_0", 1, "(Calculator.kt:5) > → <", MutationStatus.SURVIVED),
            MutationRecord("sample.Loop_2", 0, "(Loop.kt:9) < → <=", MutationStatus.TIMED_OUT),
            MutationRecord("sample.Loop_3", 0, "(Loop.kt:11) \"x\" → \"\"", MutationStatus.UNTESTED)
        )

        val parsed = MutflowFiles.parseSessionResultsJson(
            MutflowFiles.buildSessionResultsJson("sample.LoopTest", records)
        )

        assertEquals(SessionResultsContent("sample.LoopTest", records), parsed)
    }

    @Test
    fun emptySessionResultsJsonRoundTripsThroughParser() {
        val json = MutflowFiles.buildSessionResultsJson("sample.EmptyTest", emptyList())
        assertEquals("{\"formatVersion\":1,\"testClass\":\"sample.EmptyTest\",\"mutations\":[]}\n", json)
        assertEquals(SessionResultsContent("sample.EmptyTest", emptyList()), MutflowFiles.parseSessionResultsJson(json))
    }

    @Test
    fun abortJsonRoundTripsThroughParser() {
        val abort = AbortContent(
            testClass = "sample.LoopTest",
            testId = "waits \"forever\"",
            mutation = "(Loop.kt:9) < → <=",
            limitMs = 3_000_000_000L,
            graceMs = 10_000L,
            message = "[mutflow] ABORT: test 'waits' has not returned.\nSecond line"
        )

        assertEquals(abort, MutflowFiles.parseAbortJson(MutflowFiles.buildAbortJson(abort)))
    }

    @Test
    fun abortJsonWithoutMutationWritesNullAndRoundTrips() {
        val abort = AbortContent("sample.LoopTest", "waits", null, 100L, 300L, "[mutflow] ABORT: test 'waits'")

        val json = MutflowFiles.buildAbortJson(abort)

        assertEquals(
            "{\"formatVersion\":1,\"testClass\":\"sample.LoopTest\",\"testId\":\"waits\",\"mutation\":null," +
                "\"limitMs\":100,\"graceMs\":300,\"message\":\"[mutflow] ABORT: test 'waits'\"}\n",
            json
        )
        assertEquals(abort, MutflowFiles.parseAbortJson(json))
    }

    @Test
    fun abortParserRejectsAMissingMutationField() {
        val json = "{\"formatVersion\":1,\"testClass\":\"t\",\"testId\":\"i\",\"limitMs\":1,\"graceMs\":1,\"message\":\"m\"}"
        val error = assertFailsWith<MutflowFileFormatException> { MutflowFiles.parseAbortJson(json) }
        assertTrue("mutation" in error.message!!, error.message)
    }

    @Test
    fun parserRejectsUnknownMutationStatus() {
        val json = "{\"formatVersion\":1,\"testClass\":\"t\",\"mutations\":[" +
            "{\"pointId\":\"p\",\"variantIndex\":0,\"displayName\":\"d\",\"status\":\"MAYBE\",\"killedBy\":[]}]}"
        val error = assertFailsWith<MutflowFileFormatException> { MutflowFiles.parseSessionResultsJson(json) }
        assertTrue("MAYBE" in error.message!!, error.message)
    }

    @Test
    fun parserRejectsUnknownFormatVersion() {
        val json = "{\"formatVersion\":99,\"points\":[]}"
        val e = assertFailsWith<MutflowFileFormatException> {
            MutflowFiles.parseDiscoveryJson(json)
        }
        assertTrue("formatVersion 99" in e.message!!)
    }

    @Test
    fun parserRejectsMalformedJson() {
        assertFailsWith<MutflowFileFormatException> {
            MutflowFiles.parseDiscoveryJson("{\"formatVersion\":1,\"points\":[")
        }
        assertFailsWith<MutflowFileFormatException> {
            MutflowFiles.parseResultJson("not json at all")
        }
    }

    @Test
    fun parserRejectsInvalidJsonIntegers() {
        fun parse(index: String) = MutflowFiles.parseResultJson(
            """{"formatVersion":1,"pointId":"p","variantIndex":$index,"touched":true,"timedOut":false}"""
        )

        assertEquals(0, parse("-0").variantIndex)
        assertEquals(10, parse("10").variantIndex)
        for (index in listOf("01", "-01", "1\u0662", "\u0661")) {
            assertFailsWith<MutflowFileFormatException>(index) { parse(index) }
        }
    }

    @Test
    fun parserRejectsMalformedJsonStrings() {
        fun parse(name: String) = MutflowFiles.parseSessionResultsJson(
            """{"formatVersion":1,"testClass":"$name","mutations":[]}"""
        )

        assertEquals("A\n", parse("\\u0041\\n").testClass)
        // Space is the first character after the rejected control range.
        assertEquals("a b", parse("a b").testClass)
        for (name in listOf("a\nb", "a\tb", "a\u0000b", "a\u001fb", "\\u+041", "\\u-001", "\\u00\u0661A")) {
            assertFailsWith<MutflowFileFormatException> { parse(name) }
        }
    }

    @Test
    fun parserRejectsMissingFields() {
        val e = assertFailsWith<MutflowFileFormatException> {
            MutflowFiles.parseResultJson("{\"formatVersion\":1,\"pointId\":\"a\",\"variantIndex\":0,\"touched\":true}")
        }
        assertTrue("timedOut" in e.message!!)
    }

    @Test
    fun jsonStringEscapesQuotesBackslashesAndControlChars() {
        assertEquals("\"plain\"", MutflowFiles.jsonString("plain"))
        assertEquals("\"say \\\"hi\\\"\"", MutflowFiles.jsonString("say \"hi\""))
        assertEquals("\"back\\\\slash\"", MutflowFiles.jsonString("back\\slash"))
        assertEquals("\"line\\nbreak\"", MutflowFiles.jsonString("line\nbreak"))
        assertEquals("\"tab\\there\"", MutflowFiles.jsonString("tab\there"))
        assertEquals("\"cr\\rhere\"", MutflowFiles.jsonString("cr\rhere"))
        // A control character without a shorthand escape (U+0001).
        assertEquals("\"a\\u0001b\"", MutflowFiles.jsonString("a\u0001b"))
    }
}
