package us.theworkmans.proseplow.core.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [CalculatorTools]: Python-compatible operator precedence, floor division and
 * modulo on positive and negative operands, scientific notation and numeric underscores, 34-digit
 * `DECIMAL128` accuracy, API-28-safe roots and transcendentals, multi-line variable assignments,
 * and adversarial DoS/crash inputs.
 */
class CalculatorToolsTest {

    private val calculator = CalculatorTools()

    private fun evalOk(expression: String): String {
        val result = calculator.execute(ToolCall(CalculatorTools.CALCULATE, mapOf("expression" to expression)))
        assertFalse("Expected '$expression' to succeed, got: ${result.output}", result.isError)
        return result.output
    }

    private fun evalErr(expression: String): ToolResult {
        val result = calculator.execute(ToolCall(CalculatorTools.CALCULATE, mapOf("expression" to expression)))
        assertTrue("Expected '$expression' to fail, got: ${result.output}", result.isError)
        assertEquals("calculate (error)", result.summary)
        assertTrue("Expected line/column diagnostic, got: ${result.output}", result.output.startsWith("Error at line "))
        return result
    }

    @Test
    fun `operator precedence matches Python including unary minus vs right-associative power and caret`() {
        assertEquals("14", evalOk("2 + 3 * 4"))
        assertEquals("20", evalOk("(2 + 3) * 4"))
        assertEquals("-4", evalOk("-2**2"))
        assertEquals("-4", evalOk("-2^2"))
        assertEquals("4", evalOk("(-2)**2"))
        assertEquals("4", evalOk("(-2)^2"))
        assertEquals("512", evalOk("2**3**2"))
        assertEquals("512", evalOk("2^3^2"))
        assertEquals("64", evalOk("(2**3)**2"))
        assertEquals("0.125", evalOk("2**-3"))
        assertEquals("-0.25", evalOk("-2**-2"))
        assertEquals("8", evalOk("+2**3"))
        assertEquals("5", evalOk("--5"))
        assertEquals("-5", evalOk("-+5"))
        assertEquals("1", evalOk("0**0"))
        assertEquals("1", evalOk("(-99)**0"))
        assertEquals("0", evalOk("0**5"))
        assertEquals("1", evalOk("(-1)**(10**500)"))
        assertEquals("-1", evalOk("(-1)**999999999999"))
    }

    @Test
    fun `floor division and modulo follow Python floor semantics across all sign combinations`() {
        assertEquals("3", evalOk("7 // 2"))
        assertEquals("1", evalOk("7 % 2"))

        assertEquals("-4", evalOk("-7 // 2"))
        assertEquals("1", evalOk("-7 % 2"))

        assertEquals("-4", evalOk("7 // -2"))
        assertEquals("-1", evalOk("7 % -2"))

        assertEquals("3", evalOk("-7 // -2"))
        assertEquals("-1", evalOk("-7 % -2"))

        assertEquals("-3", evalOk("-6 // 2"))
        assertEquals("0", evalOk("-6 % 2"))

        assertEquals("3", evalOk("7.5 // 2"))
        assertEquals("-4", evalOk("-7.5 // 2"))
        assertEquals("0.5", evalOk("-7.5 % 2"))
        assertEquals("0", evalOk("0.3 % 0.1"))

        assertEquals("0", evalOk("1 // 5"))
        assertEquals("-1", evalOk("-1 // 5"))
        assertEquals("4", evalOk("-1 % 5"))
        assertEquals("0", evalOk("1e-500 // 10"))
        assertEquals("-1", evalOk("-1e-500 // 10"))
        assertEquals("1", evalOk("1e900 % 7"))
    }

    @Test
    fun `scientific notation and numeric underscores accept valid literals and reject malformed placements`() {
        assertEquals("3.14", evalOk("3.14"))
        assertEquals("0.5", evalOk(".5"))
        assertEquals("5", evalOk("5."))
        assertEquals("0.00015", evalOk("1.5e-4"))
        assertEquals("20000000000", evalOk("2E+10"))
        assertEquals("1000000", evalOk("1_000_000"))
        assertEquals("1000.5", evalOk("1_000.50"))
        assertEquals("0.123456", evalOk("0.123_456"))
        assertEquals("1000", evalOk("1_0e+0_2"))
        assertEquals("0", evalOk("0e9999999"))
        assertEquals("0", evalOk("-0.0"))

        for (bad in listOf(
            "_1",
            "1_",
            "1__0",
            "1_.0",
            "1._0",
            "._5",
            ".5_",
            "1_e5",
            "1e_5",
            "1e5_",
            ".",
            "1.2.3",
            "1..2",
            "1e",
            "1e+",
            "1e-",
            "2x",
        )) {
            evalErr(bad)
        }
    }

    @Test
    fun `DECIMAL128 BigDecimal evaluation delivers full 34-digit precision without float drift`() {
        assertEquals("0.3", evalOk("0.1 + 0.2"))
        assertEquals("0", evalOk("0.1 + 0.1 + 0.1 - 0.3"))
        assertEquals("1.414213562373095048801688724209698", evalOk("sqrt(2)"))
        assertEquals("1.414213562373095048801688724209698", evalOk("2 ** 0.5"))
        assertEquals("2", evalOk("sqrt(2) ** 2"))
        assertEquals("0.3333333333333333333333333333333333", evalOk("1 / 3"))
        assertEquals("1", evalOk("(1 / 3) * 3"))
        assertEquals("10", evalOk("e ** ln(10)"))

        // Exact 30- and 31-digit integer arithmetic well beyond IEEE-754 Double's 53-bit mantissa.
        assertEquals(
            "123456789012345678901234567891",
            evalOk("123456789012345678901234567890 + 1"),
        )
        assertEquals(
            "1",
            evalOk("999999999999999999999999999999 - 999999999999999999999999999998"),
        )
        assertEquals(
            "1000000000000002000000000000001",
            evalOk("1000000000000001 * 1000000000000001"),
        )

        // Clean normalised scientific output for extreme magnitudes without trailing zero noise.
        assertEquals("1e+100", evalOk("10 ** 100"))
        assertEquals("1.5e-20", evalOk("1.5 * 10 ** -20"))
        assertEquals("1e+300", evalOk("sqrt(1e600)"))
        assertEquals("1e-300", evalOk("sqrt(1e-600)"))

        // Near-unity logarithms and large-exponent powers preserve full 34-digit DECIMAL128 accuracy without cancellation.
        assertEquals("-1e-34", evalOk("ln(0.9999999999999999999999999999999999)"))
        assertEquals("-1e-34", evalOk("ln(1 - 1e-34)"))
        assertEquals(
            "-1.000000000000000000000000000000001e-33",
            evalOk("ln(0.999999999999999999999999999999999)"),
        )
        assertEquals(
            "2.999999999999999999999999955e-26",
            evalOk("ln(1.00000000000000000000000003)"),
        )
        assertEquals(
            "2.999999999999999999999999955e-26",
            evalOk("ln(1 + 3e-26)"),
        )
        assertEquals(
            "-4.342944819032518276511289189168222e-31",
            evalOk("log10(0.999999999999999999999999999999)"),
        )
        assertEquals(
            "2.718281828459045235346696062210367",
            evalOk("(1 + 1e-20) ** (10**20)"),
        )
        assertEquals(
            "20.08553692318766774092852965458163",
            evalOk("(1 + 3e-33) ** (10**33)"),
        )
        assertEquals(
            "0.3678794411714423215955237701614607",
            evalOk("(0.999999999999999999999999999999999) ** (10**33)"),
        )
        assertEquals("-1e-200", evalOk("sin(-1e-200)"))
    }

    @Test
    fun `constants and all built-in math functions evaluate accurately`() {
        assertEquals("3.141592653589793238462643383279503", evalOk("pi"))
        assertEquals("2.718281828459045235360287471352662", evalOk("e"))

        assertEquals("0", evalOk("sqrt(0)"))
        assertEquals("12", evalOk("sqrt(144)"))
        assertEquals("1.5", evalOk("sqrt(2.25)"))

        assertEquals("42.5", evalOk("abs(-42.5)"))
        assertEquals("42.5", evalOk("abs(42.5)"))
        assertEquals("0", evalOk("abs(0)"))

        assertEquals("2", evalOk("round(2.5)"))
        assertEquals("4", evalOk("round(3.5)"))
        assertEquals("-2", evalOk("round(-2.5)"))
        assertEquals("3.14", evalOk("round(3.14159, 2)"))
        assertEquals("1200", evalOk("round(1234, -2)"))
        assertEquals("0", evalOk("round(40, -2)"))
        assertEquals("1e+500", evalOk("round(1e500, 2)"))
        assertEquals("0", evalOk("round(1e-500, 2)"))

        assertEquals("3", evalOk("floor(3.9)"))
        assertEquals("-4", evalOk("floor(-3.1)"))
        assertEquals("0", evalOk("floor(0.5)"))
        assertEquals("-1", evalOk("floor(-0.5)"))
        assertEquals("5", evalOk("floor(5)"))

        assertEquals("4", evalOk("ceil(3.1)"))
        assertEquals("-3", evalOk("ceil(-3.9)"))
        assertEquals("1", evalOk("ceil(0.5)"))
        assertEquals("0", evalOk("ceil(-0.5)"))
        assertEquals("5", evalOk("ceil(5)"))

        assertEquals("-12.5", evalOk("min(5, -12.5, 9, 0)"))
        assertEquals("9", evalOk("max(5, -12.5, 9, 0)"))

        assertEquals("0", evalOk("sin(0)"))
        assertEquals("0", evalOk("sin(pi)"))
        assertEquals("0.5", evalOk("sin(pi / 6)"))
        assertEquals("1", evalOk("cos(0)"))
        assertEquals("0", evalOk("cos(pi / 2)"))
        assertEquals("0.5", evalOk("cos(pi / 3)"))
        assertEquals("-1", evalOk("cos(pi)"))
        assertEquals("-0.5", evalOk("sin(-pi / 6)"))
        assertEquals("0", evalOk("tan(0)"))
        assertEquals("0", evalOk("tan(pi)"))
        assertEquals("1", evalOk("tan(pi / 4)"))

        assertEquals("0", evalOk("ln(1)"))
        assertEquals("1", evalOk("ln(e)"))
        assertEquals("0", evalOk("log10(1)"))
        assertEquals("3", evalOk("log10(1000)"))
        assertEquals("-2", evalOk("log10(0.01)"))
        assertEquals("500", evalOk("log10(10 ** 500)"))
    }

    @Test
    fun `multi-line and semicolon scripts support variable assignments and flat long sums`() {
        val script = """
            x = 19.95 * 3

            tax = x * 0.08
            round(x + tax, 2)
        """.trimIndent()
        assertEquals("64.64", evalOk(script))
        assertEquals("64.638", evalOk("x = 19.95 * 3\r\nx * 1.08"))
        assertEquals("30", evalOk("x = 10; x = x + 5; x * 2;"))

        // A flat 100-term sum uses iterative chain evaluation and does not trip the nesting cap.
        val hundredOnes = List(100) { "1" }.joinToString(" + ")
        assertEquals("100", evalOk(hundredOnes))

        // Nesting up to the exact limit of 64 succeeds.
        val maxParens = "(".repeat(64) + "42" + ")".repeat(64)
        assertEquals("42", evalOk(maxParens))
    }

    @Test
    fun `adversarial DoS and malformed expressions never throw and report line and column diagnostics`() {
        // Magnitude / exponent / scale allocation traps rejected in O(1).
        assertTrue("overflow" in evalErr("999999**999999").output)
        assertTrue("overflow" in evalErr("(10**500)**500").output)
        assertTrue("overflow" in evalErr("(1 + 1e-25) ** (10**500)").output)
        assertTrue("underflow" in evalErr("0.99999999999999999999 ** (10**500)").output)
        assertTrue("overflow" in evalErr("1e999 // 1e-999").output)
        assertTrue("overflow" in evalErr("1e999 % 1e-999").output)
        assertTrue("overflow" in evalErr("1e999 * 1e999").output)
        assertTrue("overflow" in evalErr("1e999 / 1e-999").output)
        assertTrue("overflow" in evalErr("1e99999999999999999999").output)
        assertTrue("underflow" in evalErr("1e-99999999999999999999").output)

        // Repeated squaring loop via variables hits overflow immediately.
        val squaringScript = buildString {
            append("x = 10\n")
            repeat(15) { append("x = x * x\n") }
            append("x")
        }
        assertTrue("overflow" in evalErr(squaringScript).output)

        // Input size, token count, statement count, and nesting depth caps.
        assertTrue("4096-character limit" in evalErr("1 + ".repeat(2500) + "1").output)
        assertTrue("512 tokens" in evalErr("1 + ".repeat(300) + "1").output)
        assertTrue("64 statements" in evalErr("1;\n".repeat(65)).output)
        assertTrue("nesting depth" in evalErr("(".repeat(65) + "1" + ")".repeat(65)).output)
        assertTrue("nesting depth" in evalErr("-".repeat(65) + "1").output)
        assertTrue("nesting depth" in evalErr("2**".repeat(65) + "1").output)
        assertTrue("nesting depth" in evalErr("sqrt(".repeat(65) + "1" + ")".repeat(65)).output)

        // Division by zero and mathematical domain errors.
        assertTrue("division by zero" in evalErr("1 / 0").output)
        assertTrue("floor division by zero" in evalErr("1 // 0").output)
        assertTrue("modulo by zero" in evalErr("1 % 0").output)
        assertTrue("sqrt(x) requires x >= 0" in evalErr("sqrt(-1)").output)
        assertTrue("ln(x) requires x > 0" in evalErr("ln(0)").output)
        assertTrue("ln(x) requires x > 0" in evalErr("ln(-5)").output)
        assertTrue("log10(x) requires x > 0" in evalErr("log10(0)").output)
        assertTrue("log10(x) requires x > 0" in evalErr("log10(-10)").output)
        assertTrue("negative power" in evalErr("0 ** -1").output)
        assertTrue("negative power" in evalErr("0 ** -0.5").output)
        assertTrue("fractional power" in evalErr("(-2) ** 0.5").output)
        assertTrue("tan(x) is undefined" in evalErr("tan(pi / 2)").output)
        assertTrue("radians" in evalErr("sin(1e30)").output)
        assertTrue("between -1000 and 1000" in evalErr("round(1.5, 5000)").output)
        assertTrue("between -1000 and 1000" in evalErr("round(1.5, -5000)").output)
        assertTrue("integer 'digits'" in evalErr("round(1.5, 0.5)").output)

        // Scope, reserved identifiers, and exact multi-line diagnostics.
        val unknownVar = evalErr("x = 10\ny + x")
        assertTrue(unknownVar.output.startsWith("Error at line 2, column 1:"))
        assertTrue("unknown variable 'y'" in unknownVar.output)

        assertTrue("did you mean 'pi'" in evalErr("PI * 2").output)
        assertTrue("ln(x)" in evalErr("log(10)").output)
        assertTrue("called with parentheses" in evalErr("sqrt + 1").output)
        assertTrue("reserved constant 'pi'" in evalErr("pi = 3").output)
        assertTrue("reserved constant 'e'" in evalErr("e = 2.7").output)
        assertTrue("built-in function 'sqrt'" in evalErr("sqrt = 4").output)

        // Unicode math glyphs and Markdown/JSON wrappers get self-correction hints with exact column.
        assertTrue("use '*' instead" in evalErr("2 \u00D7 3").output)
        assertTrue("use '/' or '//' instead" in evalErr("6 \u00F7 2").output)
        assertTrue("use ASCII '-' instead" in evalErr("5 \u2212 3").output)
        assertTrue("write 'pi' instead" in evalErr("2 * \u03C0").output)
        assertTrue("call 'sqrt(x)' instead" in evalErr("\u221A(9)").output)
        assertTrue("Markdown code fences" in evalErr("```2 + 2```").output)
        assertTrue("use parentheses" in evalErr("{\"x\": 1}").output)
        assertTrue("comments are not supported" in evalErr("1 + 2 # note").output)

        // Syntax errors, arity errors, empty input, and missing parameter.
        for (malformed in listOf(
            "",
            "   \n\t  ",
            ";;;",
            "1 +",
            "* 2",
            "2 *** 3",
            "2 /// 3",
            "()",
            "(1 + 2",
            "1 + 2)",
            "min(1)",
            "max(1)",
            "sqrt()",
            "sqrt(1, 2)",
            "round()",
            "round(1, 2, 3)",
            "min(1, )",
            "1 == 1",
            "x = y = 1",
            "1 + 2 = 3",
            "2(3 + 4)",
        )) {
            evalErr(malformed)
        }

        val missingParam = calculator.execute(ToolCall(CalculatorTools.CALCULATE, emptyMap()))
        assertTrue(missingParam.isError)
        assertEquals("calculate (error)", missingParam.summary)
        assertTrue("missing required parameter 'expression'" in missingParam.output)
    }
}
