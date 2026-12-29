package us.theworkmans.proseplow.core.tools

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure-Kotlin deterministic mathematical expression evaluator backed by [BigDecimal] at IEEE 754R
 * `DECIMAL128` precision (34 decimal digits, round-half-even).
 *
 * Designed so that botched or adversarial model expressions never crash, hang, or exhaust heap
 * memory: every input passes strict length, character-set, token-count, nesting-depth,
 * statement-count, identifier-scope, and function-arity checks before evaluation, and every
 * operation enforces magnitude and step bounds before allocating [BigDecimal] intermediates. All
 * root and transcendental routines run directly over [BigDecimal] without calling API-33+
 * `BigDecimal.sqrt`, keeping full 34-digit accuracy down to Android 9 (`minSdk = 28`).
 */
class CalculatorTools {

    val definitions: List<ToolDefinition> = DEFAULT_DEFINITIONS

    /** True when [name] is handled by this tool group. */
    fun handles(name: String): Boolean = name == CALCULATE

    /**
     * Evaluates the `calculate` tool [call] and returns its [ToolResult]. Never throws for
     * malformed syntax, domain errors, division by zero, or overflow; returns `isError = true`
     * with 1-based line and column diagnostics so the model can self-correct.
     */
    fun execute(call: ToolCall): ToolResult {
        if (call.name != CALCULATE) {
            return ToolResult(
                output = "Error: unknown calculator tool '${call.name}'.",
                summary = "${call.name} (error)",
                isError = true,
            )
        }
        val raw = call.arguments[PARAM_EXPRESSION]
            ?: return errorResult(1, 1, "missing required parameter '$PARAM_EXPRESSION'.")
        return try {
            val evaluated = evaluateScript(raw)
            val formatted = formatBigDecimal(evaluated)
            ToolResult(
                output = formatted,
                summary = formatSummary(raw, formatted),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CalcException) {
            errorResult(e.line, e.column, e.reason)
        } catch (e: RuntimeException) {
            errorResult(1, 1, "calculation failed (${e.javaClass.simpleName}).")
        }
    }

    private fun errorResult(line: Int, column: Int, reason: String): ToolResult = ToolResult(
        output = "Error at line $line, column $column: $reason",
        summary = ERROR_SUMMARY,
        isError = true,
    )

    private class CalcException(
        val line: Int,
        val column: Int,
        val reason: String,
    ) : RuntimeException(reason)

    private sealed interface Token {
        val line: Int
        val col: Int

        data class NumberLit(val value: BigDecimal, override val line: Int, override val col: Int) : Token
        data class Ident(val name: String, override val line: Int, override val col: Int) : Token
        data class Plus(override val line: Int, override val col: Int) : Token
        data class Minus(override val line: Int, override val col: Int) : Token
        data class Star(override val line: Int, override val col: Int) : Token
        data class Slash(override val line: Int, override val col: Int) : Token
        data class FloorDiv(override val line: Int, override val col: Int) : Token
        data class Percent(override val line: Int, override val col: Int) : Token
        data class Power(override val line: Int, override val col: Int) : Token
        data class Assign(override val line: Int, override val col: Int) : Token
        data class LParen(override val line: Int, override val col: Int) : Token
        data class RParen(override val line: Int, override val col: Int) : Token
        data class Comma(override val line: Int, override val col: Int) : Token
        data class Separator(override val line: Int, override val col: Int) : Token
        data class Eof(override val line: Int, override val col: Int) : Token
    }

    private enum class BinaryOp { ADD, SUB, MUL, DIV, FLOOR_DIV, MOD }
    private enum class UnaryOp { PLUS, MINUS }

    private data class ChainStep(val op: BinaryOp, val right: Expr, val line: Int, val col: Int)

    private sealed interface Expr {
        val line: Int
        val col: Int

        data class NumberExpr(val value: BigDecimal, override val line: Int, override val col: Int) : Expr
        data class VarRef(val name: String, override val line: Int, override val col: Int) : Expr
        data class UnaryExpr(val op: UnaryOp, val operand: Expr, override val line: Int, override val col: Int) : Expr
        data class PowerExpr(val base: Expr, val exponent: Expr, override val line: Int, override val col: Int) : Expr
        data class LinearChain(val first: Expr, val steps: List<ChainStep>, override val line: Int, override val col: Int) : Expr
        data class FuncCall(val name: String, val args: List<Expr>, override val line: Int, override val col: Int) : Expr
    }

    private sealed interface Stmt {
        data class AssignStmt(val name: String, val expr: Expr, val line: Int, val col: Int) : Stmt
        data class ExprStmt(val expr: Expr) : Stmt
    }

    private fun evaluateScript(rawInput: String): BigDecimal {
        if (rawInput.length > MAX_EXPRESSION_LENGTH) {
            throw CalcException(
                1,
                1,
                "expression length (${rawInput.length} characters) exceeds the $MAX_EXPRESSION_LENGTH-character limit.",
            )
        }
        val source = normalizeLineEndings(rawInput)
        lintCharacters(source)
        val tokens = tokenize(source)
        val statements = Parser(tokens).parseScript()
        lintSemantics(statements)
        return Evaluator().run(statements)
    }

    private fun normalizeLineEndings(raw: String): String {
        if ('\r' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\r') {
                out.append('\n')
                if (i + 1 < raw.length && raw[i + 1] == '\n') i++
            } else {
                out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun lintCharacters(source: String) {
        var line = 1
        var col = 1
        var hasNonWhitespace = false
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\n') {
                line++
                col = 1
                i++
                continue
            }
            if (ch == ' ' || ch == '\t') {
                col++
                i++
                continue
            }
            hasNonWhitespace = true
            if (!isAllowedMathChar(ch)) {
                val cp = source.codePointAt(i)
                throw CalcException(line, col, disallowedCharReason(ch, cp))
            }
            col++
            i++
        }
        if (!hasNonWhitespace) {
            throw CalcException(1, 1, "expression must not be empty.")
        }
    }

    private fun isAllowedMathChar(ch: Char): Boolean =
        ch in '0'..'9' ||
            ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch == '_' ||
            ch == '+' || ch == '-' || ch == '*' || ch == '/' || ch == '%' || ch == '^' ||
            ch == '(' || ch == ')' || ch == ',' || ch == '.' || ch == '=' || ch == ';'

    private fun disallowedCharReason(ch: Char, codePoint: Int): String = when (codePoint) {
        0x00D7 -> "unsupported multiplication sign; use '*' instead."
        0x00F7 -> "unsupported division sign; use '/' or '//' instead."
        0x2212, 0x2013, 0x2014 -> "unsupported Unicode dash; use ASCII '-' instead."
        0x03C0 -> "unsupported Unicode pi symbol; write 'pi' instead."
        0x221A -> "unsupported square-root symbol; call 'sqrt(x)' instead."
        '`'.code -> "unexpected backtick '`'; pass a plain mathematical expression without Markdown code fences."
        '{'.code, '}'.code, '['.code, ']'.code -> "unexpected bracket '$ch'; use parentheses '(...)' for grouping."
        '"'.code, '\''.code -> "unexpected quote '$ch'; string literals are not supported in mathematical expressions."
        '<'.code, '>'.code, '!'.code -> "comparison and boolean operators ('$ch') are not supported; pass an arithmetic expression."
        '#'.code -> "unexpected '#'; comments are not supported, pass pure mathematical expressions."
        else -> if (codePoint < 32 || codePoint == 127) {
            "unexpected control character (${formatCodePoint(codePoint)})."
        } else {
            "unsupported character (${formatCodePoint(codePoint)}); use ASCII numbers, operators (+, -, *, /, //, %, **, ^), parentheses, and functions."
        }
    }

    private fun formatCodePoint(cp: Int): String =
        "U+" + cp.toString(16).uppercase().padStart(4, '0')

    private fun tokenize(source: String): List<Token> {
        val tokens = ArrayList<Token>()
        var nonSepCount = 0
        var i = 0
        var line = 1
        var col = 1

        fun emit(token: Token) {
            if (token !is Token.Separator && token !is Token.Eof) {
                nonSepCount++
                if (nonSepCount > MAX_TOKENS) {
                    throw CalcException(
                        token.line,
                        token.col,
                        "expression exceeds the maximum of $MAX_TOKENS tokens.",
                    )
                }
            }
            tokens += token
        }

        while (i < source.length) {
            val ch = source[i]
            when {
                ch == ' ' || ch == '\t' -> {
                    i++
                    col++
                }
                ch == '\n' -> {
                    emit(Token.Separator(line, col))
                    i++
                    line++
                    col = 1
                }
                ch == ';' -> {
                    emit(Token.Separator(line, col))
                    i++
                    col++
                }
                ch in '0'..'9' || ch == '.' -> {
                    val startLine = line
                    val startCol = col
                    val startIdx = i
                    while (i < source.length && (source[i] in '0'..'9' || source[i] == '_')) {
                        i++
                        col++
                    }
                    val intRaw = source.substring(startIdx, i)
                    var fracRaw = ""
                    var hasDot = false
                    if (i < source.length && source[i] == '.') {
                        hasDot = true
                        i++
                        col++
                        val fracStart = i
                        while (i < source.length && (source[i] in '0'..'9' || source[i] == '_')) {
                            i++
                            col++
                        }
                        fracRaw = source.substring(fracStart, i)
                    }
                    if (intRaw.isEmpty() && fracRaw.isEmpty()) {
                        throw CalcException(startLine, startCol, "expected digits around decimal point '.'.")
                    }
                    if (intRaw.isNotEmpty() && !isValidDigitGroup(intRaw)) {
                        throw CalcException(startLine, startCol, "invalid underscore placement in numeric literal.")
                    }
                    if (fracRaw.isNotEmpty() && !isValidDigitGroup(fracRaw)) {
                        throw CalcException(startLine, startCol, "invalid underscore placement after decimal point.")
                    }
                    if (hasDot && i < source.length && source[i] == '.') {
                        throw CalcException(line, col, "unexpected second decimal point '.' in numeric literal.")
                    }
                    var expSign = 1
                    var expRaw = ""
                    if (i < source.length && (source[i] == 'e' || source[i] == 'E')) {
                        i++
                        col++
                        if (i < source.length && (source[i] == '+' || source[i] == '-')) {
                            if (source[i] == '-') expSign = -1
                            i++
                            col++
                        }
                        val expStart = i
                        while (i < source.length && (source[i] in '0'..'9' || source[i] == '_')) {
                            i++
                            col++
                        }
                        expRaw = source.substring(expStart, i)
                        if (expRaw.isEmpty()) {
                            throw CalcException(startLine, startCol, "incomplete scientific notation: expected exponent digits after 'e'.")
                        }
                        if (!isValidDigitGroup(expRaw)) {
                            throw CalcException(startLine, startCol, "invalid underscore placement in exponent.")
                        }
                    }
                    if (i < source.length && (source[i] in 'a'..'z' || source[i] in 'A'..'Z' || source[i] == '_' || source[i] == '.')) {
                        throw CalcException(
                            line,
                            col,
                            "unexpected '${source[i]}' immediately after numeric literal; use '*' for multiplication.",
                        )
                    }
                    val parsed = parseBigDecimalLiteral(intRaw, fracRaw, expSign, expRaw, startLine, startCol)
                    emit(Token.NumberLit(parsed, startLine, startCol))
                }
                ch in 'a'..'z' || ch in 'A'..'Z' -> {
                    val startLine = line
                    val startCol = col
                    val startIdx = i
                    while (i < source.length && (source[i] in 'a'..'z' || source[i] in 'A'..'Z' || source[i] in '0'..'9' || source[i] == '_')) {
                        i++
                        col++
                    }
                    val ident = source.substring(startIdx, i)
                    emit(Token.Ident(ident, startLine, startCol))
                }
                ch == '_' -> {
                    throw CalcException(
                        line,
                        col,
                        "unexpected leading underscore '_'; numeric literals and variable names must not start with '_'.",
                    )
                }
                ch == '+' -> {
                    emit(Token.Plus(line, col))
                    i++
                    col++
                }
                ch == '-' -> {
                    emit(Token.Minus(line, col))
                    i++
                    col++
                }
                ch == '*' -> {
                    if (i + 1 < source.length && source[i + 1] == '*') {
                        emit(Token.Power(line, col))
                        i += 2
                        col += 2
                    } else {
                        emit(Token.Star(line, col))
                        i++
                        col++
                    }
                }
                ch == '/' -> {
                    if (i + 1 < source.length && source[i + 1] == '/') {
                        emit(Token.FloorDiv(line, col))
                        i += 2
                        col += 2
                    } else {
                        emit(Token.Slash(line, col))
                        i++
                        col++
                    }
                }
                ch == '%' -> {
                    emit(Token.Percent(line, col))
                    i++
                    col++
                }
                ch == '^' -> {
                    emit(Token.Power(line, col))
                    i++
                    col++
                }
                ch == '=' -> {
                    if (i + 1 < source.length && source[i + 1] == '=') {
                        throw CalcException(
                            line,
                            col,
                            "equality comparison '==' is not supported; use '=' for variable assignment or pass an arithmetic expression.",
                        )
                    }
                    emit(Token.Assign(line, col))
                    i++
                    col++
                }
                ch == '(' -> {
                    emit(Token.LParen(line, col))
                    i++
                    col++
                }
                ch == ')' -> {
                    emit(Token.RParen(line, col))
                    i++
                    col++
                }
                ch == ',' -> {
                    emit(Token.Comma(line, col))
                    i++
                    col++
                }
                else -> throw CalcException(line, col, "unexpected character '$ch'.")
            }
        }
        tokens += Token.Eof(line, col)
        return tokens
    }

    private fun isValidDigitGroup(group: String): Boolean {
        if (group.isEmpty()) return false
        if (group[0] !in '0'..'9' || group[group.lastIndex] !in '0'..'9') return false
        for (idx in 1 until group.length) {
            if (group[idx] == '_' && group[idx - 1] == '_') return false
        }
        return true
    }

    private fun parseBigDecimalLiteral(
        intRaw: String,
        fracRaw: String,
        expSign: Int,
        expRaw: String,
        line: Int,
        col: Int,
    ): BigDecimal {
        val intDigits = intRaw.replace("_", "")
        val fracDigits = fracRaw.replace("_", "")
        val expDigits = expRaw.replace("_", "")
        val firstNonZeroInt = intDigits.indexOfFirst { it != '0' }
        val firstNonZeroFrac = if (firstNonZeroInt < 0) fracDigits.indexOfFirst { it != '0' } else -1
        if (firstNonZeroInt < 0 && firstNonZeroFrac < 0) {
            return BigDecimal.ZERO
        }
        val mantissaExp = if (firstNonZeroInt >= 0) {
            (intDigits.length - 1 - firstNonZeroInt).toLong()
        } else {
            -(firstNonZeroFrac + 1).toLong()
        }
        var parsedExp = 0L
        if (expDigits.isNotEmpty()) {
            for (ch in expDigits) {
                parsedExp = parsedExp * 10L + (ch - '0').toLong()
                if (parsedExp > 100_000L) break
            }
            parsedExp *= expSign.toLong()
        }
        val totalExp = mantissaExp + parsedExp
        if (totalExp > MAX_DECIMAL_EXPONENT) {
            throw CalcException(line, col, "numeric literal overflow: magnitude exceeds 10^$MAX_DECIMAL_EXPONENT.")
        }
        if (totalExp < -MAX_DECIMAL_EXPONENT) {
            throw CalcException(line, col, "numeric literal underflow: magnitude is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
        }
        val cleanText = buildString(intDigits.length + fracDigits.length + expDigits.length + 4) {
            if (intDigits.isEmpty()) append('0') else append(intDigits)
            if (fracDigits.isNotEmpty()) {
                append('.')
                append(fracDigits)
            }
            if (expDigits.isNotEmpty()) {
                append('e')
                if (expSign < 0) append('-')
                append(expDigits)
            }
        }
        val bd = BigDecimal(cleanText, WORK_MC)
        return checkAndNormalize(bd, line, col)
    }

    private inner class Parser(private val tokens: List<Token>) {
        private var pos = 0

        private fun current(): Token = tokens[pos]
        private fun peekNext(): Token = tokens[(pos + 1).coerceAtMost(tokens.lastIndex)]
        private fun advance(): Token = tokens[pos++]

        fun parseScript(): List<Stmt> {
            val statements = ArrayList<Stmt>()
            skipSeparators()
            while (current() !is Token.Eof) {
                if (statements.size >= MAX_STATEMENTS) {
                    val tok = current()
                    throw CalcException(tok.line, tok.col, "script exceeds the maximum of $MAX_STATEMENTS statements.")
                }
                statements += parseStatement()
                val next = current()
                if (next is Token.Separator) {
                    skipSeparators()
                } else if (next !is Token.Eof) {
                    throw unexpectedTokenError(next)
                }
            }
            if (statements.isEmpty()) {
                throw CalcException(1, 1, "expression must contain at least one statement.")
            }
            return statements
        }

        private fun skipSeparators() {
            while (current() is Token.Separator) {
                pos++
            }
        }

        private fun parseStatement(): Stmt {
            val first = current()
            if (first is Token.Ident && peekNext() is Token.Assign) {
                advance() // identifier
                advance() // '='
                val rhs = parseExpr(0)
                return Stmt.AssignStmt(first.name, rhs, first.line, first.col)
            }
            return Stmt.ExprStmt(parseExpr(0))
        }

        private fun parseExpr(depth: Int): Expr = parseAdd(depth)

        private fun parseAdd(depth: Int): Expr {
            val first = parseMul(depth)
            var steps: ArrayList<ChainStep>? = null
            while (true) {
                val tok = current()
                val op = when (tok) {
                    is Token.Plus -> BinaryOp.ADD
                    is Token.Minus -> BinaryOp.SUB
                    else -> break
                }
                advance()
                val right = parseMul(depth)
                if (steps == null) steps = ArrayList()
                steps += ChainStep(op, right, tok.line, tok.col)
            }
            return if (steps == null) first else Expr.LinearChain(first, steps, first.line, first.col)
        }

        private fun parseMul(depth: Int): Expr {
            val first = parseUnary(depth)
            var steps: ArrayList<ChainStep>? = null
            while (true) {
                val tok = current()
                val op = when (tok) {
                    is Token.Star -> BinaryOp.MUL
                    is Token.Slash -> BinaryOp.DIV
                    is Token.FloorDiv -> BinaryOp.FLOOR_DIV
                    is Token.Percent -> BinaryOp.MOD
                    else -> break
                }
                advance()
                val right = parseUnary(depth)
                if (steps == null) steps = ArrayList()
                steps += ChainStep(op, right, tok.line, tok.col)
            }
            return if (steps == null) first else Expr.LinearChain(first, steps, first.line, first.col)
        }

        private fun parseUnary(depth: Int): Expr {
            val tok = current()
            if (tok is Token.Plus || tok is Token.Minus) {
                checkDepth(depth + 1, tok.line, tok.col)
                advance()
                val operand = parseUnary(depth + 1)
                val op = if (tok is Token.Plus) UnaryOp.PLUS else UnaryOp.MINUS
                return Expr.UnaryExpr(op, operand, tok.line, tok.col)
            }
            return parsePower(depth)
        }

        private fun parsePower(depth: Int): Expr {
            val base = parsePrimary(depth)
            val tok = current()
            if (tok is Token.Power) {
                checkDepth(depth + 1, tok.line, tok.col)
                advance()
                val exponent = parseUnary(depth + 1)
                return Expr.PowerExpr(base, exponent, tok.line, tok.col)
            }
            return base
        }

        private fun parsePrimary(depth: Int): Expr {
            when (val tok = current()) {
                is Token.NumberLit -> {
                    advance()
                    return Expr.NumberExpr(tok.value, tok.line, tok.col)
                }
                is Token.LParen -> {
                    checkDepth(depth + 1, tok.line, tok.col)
                    advance()
                    if (current() is Token.RParen) {
                        throw CalcException(tok.line, tok.col, "empty parentheses '()' are not a valid expression.")
                    }
                    val inner = parseExpr(depth + 1)
                    val close = current()
                    if (close !is Token.RParen) {
                        throw CalcException(
                            close.line,
                            close.col,
                            "unclosed '(' (opened at line ${tok.line}, column ${tok.col}); expected ')'.",
                        )
                    }
                    advance()
                    return inner
                }
                is Token.Ident -> {
                    advance()
                    if (current() is Token.LParen) {
                        val open = advance()
                        checkDepth(depth + 1, open.line, open.col)
                        val args = ArrayList<Expr>()
                        if (current() !is Token.RParen) {
                            while (true) {
                                args += parseExpr(depth + 1)
                                if (current() is Token.Comma) {
                                    val comma = advance()
                                    if (current() is Token.RParen) {
                                        throw CalcException(
                                            comma.line,
                                            comma.col,
                                            "unexpected trailing ',' in call to '${tok.name}'.",
                                        )
                                    }
                                    if (args.size >= MAX_FUNCTION_ARGS) {
                                        val nextTok = current()
                                        throw CalcException(
                                            nextTok.line,
                                            nextTok.col,
                                            "function call '${tok.name}' exceeds the maximum of $MAX_FUNCTION_ARGS arguments.",
                                        )
                                    }
                                } else {
                                    break
                                }
                            }
                        }
                        val close = current()
                        if (close !is Token.RParen) {
                            throw CalcException(
                                close.line,
                                close.col,
                                "unclosed '(' in call to '${tok.name}' (opened at line ${open.line}, column ${open.col}); expected ')' or ','.",
                            )
                        }
                        advance()
                        return Expr.FuncCall(tok.name, args, tok.line, tok.col)
                    }
                    return Expr.VarRef(tok.name, tok.line, tok.col)
                }
                else -> throw expectedOperandError(tok)
            }
        }

        private fun checkDepth(nextDepth: Int, line: Int, col: Int) {
            if (nextDepth > MAX_NESTING_DEPTH) {
                throw CalcException(line, col, "expression nesting depth exceeds the maximum of $MAX_NESTING_DEPTH.")
            }
        }

        private fun expectedOperandError(tok: Token): CalcException = when (tok) {
            is Token.Eof, is Token.Separator ->
                CalcException(tok.line, tok.col, "unexpected end of expression; expected a number, variable, function call, or '('.")
            is Token.RParen ->
                CalcException(tok.line, tok.col, "unexpected ')'; no matching '('.")
            is Token.Comma ->
                CalcException(tok.line, tok.col, "unexpected ','; commas are only valid between function arguments.")
            is Token.Assign ->
                CalcException(tok.line, tok.col, "unexpected '='; variable assignment must appear at the start of a statement.")
            else ->
                CalcException(tok.line, tok.col, "unexpected operator ${describeToken(tok)}; expected a number, variable, or '('.")
        }

        private fun unexpectedTokenError(tok: Token): CalcException = when (tok) {
            is Token.RParen ->
                CalcException(tok.line, tok.col, "unmatched ')'.")
            is Token.LParen ->
                CalcException(tok.line, tok.col, "unexpected '('; implicit multiplication is not supported, use '*' explicitly.")
            is Token.NumberLit, is Token.Ident ->
                CalcException(tok.line, tok.col, "unexpected ${describeToken(tok)}; missing operator (use '*' for multiplication) or statement separator.")
            is Token.Assign ->
                CalcException(tok.line, tok.col, "unexpected '='; place each variable assignment at the start of its own line or ';' statement.")
            is Token.Comma ->
                CalcException(tok.line, tok.col, "unexpected ',' outside a function call.")
            else ->
                CalcException(tok.line, tok.col, "unexpected ${describeToken(tok)}.")
        }

        private fun describeToken(tok: Token): String = when (tok) {
            is Token.NumberLit -> "number"
            is Token.Ident -> "identifier '${tok.name}'"
            is Token.Plus -> "'+'"
            is Token.Minus -> "'-'"
            is Token.Star -> "'*'"
            is Token.Slash -> "'/'"
            is Token.FloorDiv -> "'//'"
            is Token.Percent -> "'%'"
            is Token.Power -> "power operator"
            is Token.Assign -> "'='"
            is Token.LParen -> "'('"
            is Token.RParen -> "')'"
            is Token.Comma -> "','"
            is Token.Separator -> "statement separator"
            is Token.Eof -> "end of input"
        }
    }

    private fun lintSemantics(statements: List<Stmt>) {
        val definedVars = HashSet<String>()

        fun lintExpr(expr: Expr) {
            when (expr) {
                is Expr.NumberExpr -> Unit
                is Expr.VarRef -> {
                    val name = expr.name
                    if (name in BUILTIN_FUNCTIONS) {
                        throw CalcException(
                            expr.line,
                            expr.col,
                            "built-in function '$name' must be called with parentheses, e.g. '$name(...)'.",
                        )
                    }
                    if (name !in RESERVED_CONSTANTS && name !in definedVars) {
                        val lower = name.lowercase()
                        val hint = if (lower in RESERVED_CONSTANTS || lower in definedVars) {
                            " (identifiers are case-sensitive; did you mean '$lower'?)"
                        } else {
                            ""
                        }
                        throw CalcException(expr.line, expr.col, "unknown variable '$name'$hint.")
                    }
                }
                is Expr.UnaryExpr -> lintExpr(expr.operand)
                is Expr.PowerExpr -> {
                    lintExpr(expr.base)
                    lintExpr(expr.exponent)
                }
                is Expr.LinearChain -> {
                    lintExpr(expr.first)
                    for (step in expr.steps) lintExpr(step.right)
                }
                is Expr.FuncCall -> {
                    val name = expr.name
                    if (name !in BUILTIN_FUNCTIONS) {
                        if (name == "log") {
                            throw CalcException(
                                expr.line,
                                expr.col,
                                "unknown function 'log'; use 'ln(x)' for natural logarithm or 'log10(x)' for base-10 logarithm.",
                            )
                        }
                        if (name in RESERVED_CONSTANTS || name in definedVars) {
                            throw CalcException(
                                expr.line,
                                expr.col,
                                "'$name' is a numeric value, not a function; use '*' for multiplication.",
                            )
                        }
                        val lower = name.lowercase()
                        val hint = if (lower in BUILTIN_FUNCTIONS) {
                            " (function names are lowercase; did you mean '$lower'?)"
                        } else {
                            " (supported functions: $SUPPORTED_FUNCTIONS_LIST)"
                        }
                        throw CalcException(expr.line, expr.col, "unknown function '$name'$hint.")
                    }
                    validateArity(name, expr.args.size, expr.line, expr.col)
                    for (arg in expr.args) lintExpr(arg)
                }
            }
        }

        for (stmt in statements) {
            when (stmt) {
                is Stmt.AssignStmt -> {
                    lintExpr(stmt.expr)
                    if (stmt.name in RESERVED_CONSTANTS) {
                        throw CalcException(stmt.line, stmt.col, "cannot assign to reserved constant '${stmt.name}'.")
                    }
                    if (stmt.name in BUILTIN_FUNCTIONS) {
                        throw CalcException(stmt.line, stmt.col, "cannot assign to built-in function '${stmt.name}'.")
                    }
                    definedVars += stmt.name
                }
                is Stmt.ExprStmt -> lintExpr(stmt.expr)
            }
        }
    }

    private fun validateArity(name: String, argCount: Int, line: Int, col: Int) {
        when (name) {
            "min", "max" -> if (argCount < 2) {
                throw CalcException(line, col, "$name() requires at least 2 arguments, got $argCount.")
            }
            "round" -> if (argCount !in 1..2) {
                throw CalcException(line, col, "round() takes 1 or 2 arguments (round(x) or round(x, digits)), got $argCount.")
            }
            else -> if (argCount != 1) {
                throw CalcException(line, col, "$name() takes exactly 1 argument, got $argCount.")
            }
        }
    }

    private inner class Evaluator {
        private val vars = HashMap<String, BigDecimal>()
        private var steps = 0

        fun run(statements: List<Stmt>): BigDecimal {
            var last = BigDecimal.ZERO
            for (stmt in statements) {
                step(1, 1)
                last = when (stmt) {
                    is Stmt.AssignStmt -> {
                        val value = eval(stmt.expr)
                        vars[stmt.name] = value
                        value
                    }
                    is Stmt.ExprStmt -> eval(stmt.expr)
                }
            }
            return last
        }

        private fun step(line: Int, col: Int) {
            steps++
            if (steps > MAX_EVAL_STEPS) {
                throw CalcException(line, col, "calculation exceeded the maximum of $MAX_EVAL_STEPS evaluation steps.")
            }
        }

        private fun eval(expr: Expr): BigDecimal {
            step(expr.line, expr.col)
            return when (expr) {
                is Expr.NumberExpr -> expr.value
                is Expr.VarRef -> when (expr.name) {
                    "pi" -> PI_WORK
                    "e" -> E_WORK
                    else -> vars[expr.name]
                        ?: throw CalcException(expr.line, expr.col, "unknown variable '${expr.name}'.")
                }
                is Expr.UnaryExpr -> {
                    val v = eval(expr.operand)
                    when (expr.op) {
                        UnaryOp.PLUS -> v
                        UnaryOp.MINUS -> if (v.signum() == 0) BigDecimal.ZERO else v.negate()
                    }
                }
                is Expr.PowerExpr -> {
                    val base = eval(expr.base)
                    val exponent = eval(expr.exponent)
                    evalPower(base, exponent, expr.line, expr.col)
                }
                is Expr.LinearChain -> {
                    var acc = eval(expr.first)
                    for (chainStep in expr.steps) {
                        step(chainStep.line, chainStep.col)
                        val rhs = eval(chainStep.right)
                        acc = evalBinary(chainStep.op, acc, rhs, chainStep.line, chainStep.col)
                    }
                    acc
                }
                is Expr.FuncCall -> {
                    val evaluatedArgs = ArrayList<BigDecimal>(expr.args.size)
                    for (arg in expr.args) {
                        evaluatedArgs += eval(arg)
                    }
                    evalFunction(expr.name, evaluatedArgs, expr.line, expr.col)
                }
            }
        }

        private fun evalBinary(op: BinaryOp, a: BigDecimal, b: BigDecimal, line: Int, col: Int): BigDecimal = when (op) {
            BinaryOp.ADD -> checkAndNormalize(a.add(b, WORK_MC), line, col)
            BinaryOp.SUB -> checkAndNormalize(a.subtract(b, WORK_MC), line, col)
            BinaryOp.MUL -> {
                if (a.signum() == 0 || b.signum() == 0) {
                    BigDecimal.ZERO
                } else {
                    val estExp = adjustedExponent(a) + adjustedExponent(b)
                    if (estExp > MAX_DECIMAL_EXPONENT + 2) {
                        throw CalcException(line, col, "numeric overflow: product exceeds 10^$MAX_DECIMAL_EXPONENT.")
                    }
                    if (estExp < -(MAX_DECIMAL_EXPONENT + 2)) {
                        throw CalcException(line, col, "numeric underflow: product is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
                    }
                    checkAndNormalize(a.multiply(b, WORK_MC), line, col)
                }
            }
            BinaryOp.DIV -> {
                if (b.signum() == 0) {
                    throw CalcException(line, col, "division by zero.")
                }
                if (a.signum() == 0) {
                    BigDecimal.ZERO
                } else {
                    val estExp = adjustedExponent(a) - adjustedExponent(b)
                    if (estExp > MAX_DECIMAL_EXPONENT + 2) {
                        throw CalcException(line, col, "numeric overflow: quotient exceeds 10^$MAX_DECIMAL_EXPONENT.")
                    }
                    if (estExp < -(MAX_DECIMAL_EXPONENT + 2)) {
                        throw CalcException(line, col, "numeric underflow: quotient is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
                    }
                    checkAndNormalize(a.divide(b, WORK_MC), line, col)
                }
            }
            BinaryOp.FLOOR_DIV -> evalFloorDiv(a.round(MC), b.round(MC), line, col)
            BinaryOp.MOD -> evalModulo(a.round(MC), b.round(MC), line, col)
        }

        private fun evalFloorDiv(a: BigDecimal, b: BigDecimal, line: Int, col: Int): BigDecimal {
            if (b.signum() == 0) {
                throw CalcException(line, col, "floor division by zero.")
            }
            if (a.signum() == 0) return BigDecimal.ZERO
            if (a.abs() < b.abs()) {
                return if (a.signum() == b.signum()) BigDecimal.ZERO else MINUS_ONE
            }
            val estExp = adjustedExponent(a) - adjustedExponent(b)
            if (estExp > MAX_DECIMAL_EXPONENT + 1) {
                throw CalcException(line, col, "numeric overflow: floor quotient exceeds 10^$MAX_DECIMAL_EXPONENT.")
            }
            val qExact = a.divide(b, 0, RoundingMode.FLOOR)
            return checkAndNormalize(qExact.round(MC), line, col)
        }

        private fun evalModulo(a: BigDecimal, b: BigDecimal, line: Int, col: Int): BigDecimal {
            if (b.signum() == 0) {
                throw CalcException(line, col, "modulo by zero.")
            }
            if (a.signum() == 0) return BigDecimal.ZERO
            if (a.abs() < b.abs()) {
                return if (a.signum() == b.signum()) {
                    a
                } else {
                    checkAndNormalize(a.add(b, MC), line, col)
                }
            }
            val estExp = adjustedExponent(a) - adjustedExponent(b)
            if (estExp > MAX_DECIMAL_EXPONENT + 1) {
                throw CalcException(line, col, "numeric overflow: quotient in modulo exceeds 10^$MAX_DECIMAL_EXPONENT.")
            }
            val qExact = a.divide(b, 0, RoundingMode.FLOOR)
            val rem = a.subtract(qExact.multiply(b))
            return checkAndNormalize(rem.round(MC), line, col)
        }

        private fun evalPower(base: BigDecimal, exponent: BigDecimal, line: Int, col: Int): BigDecimal {
            if (exponent.signum() == 0) return BigDecimal.ONE
            if (base.signum() == 0) {
                if (exponent.signum() < 0) {
                    throw CalcException(line, col, "math domain error: 0 cannot be raised to a negative power.")
                }
                return BigDecimal.ZERO
            }
            val expStripped = exponent.stripTrailingZeros()
            val isIntExp = expStripped.scale() <= 0
            if (base.compareTo(BigDecimal.ONE) == 0) return BigDecimal.ONE
            if (base.compareTo(MINUS_ONE) == 0) {
                if (!isIntExp) {
                    throw CalcException(line, col, "math domain error: negative base cannot be raised to a fractional power.")
                }
                val isOdd = expStripped.scale() == 0 && expStripped.unscaledValue().abs().testBit(0)
                return if (isOdd) MINUS_ONE else BigDecimal.ONE
            }
            if (base.signum() < 0 && !isIntExp) {
                throw CalcException(line, col, "math domain error: negative base cannot be raised to a fractional power.")
            }

            val baseAbs = base.abs()
            val expOfExponent = adjustedExponent(exponent)
            if (expOfExponent >= 52L) {
                val baseAboveOne = baseAbs > BigDecimal.ONE
                val grows = (baseAboveOne && exponent.signum() > 0) || (!baseAboveOne && exponent.signum() < 0)
                if (grows) {
                    throw CalcException(line, col, "numeric overflow: power result exceeds 10^$MAX_DECIMAL_EXPONENT.")
                } else {
                    throw CalcException(line, col, "numeric underflow: power result is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
                }
            }

            val baseExp10 = adjustedExponent(baseAbs)
            val deltaFromOne = if (baseExp10 == 0L || baseExp10 == -1L) {
                baseAbs.subtract(BigDecimal.ONE, WORK_MC)
            } else {
                null
            }
            val log10AbsBase = if (deltaFromOne != null && deltaFromOne.abs() < NEAR_ONE_THRESHOLD) {
                deltaFromOne.toDouble() / LN10_DOUBLE
            } else {
                val mantissa = baseAbs.scaleByPowerOfTen((-baseExp10).toInt()).toDouble()
                baseExp10.toDouble() + log10(mantissa)
            }
            val estimatedLog10 = exponent.toDouble() * log10AbsBase
            if (estimatedLog10 > (MAX_DECIMAL_EXPONENT + 2).toDouble()) {
                throw CalcException(line, col, "numeric overflow: power result exceeds 10^$MAX_DECIMAL_EXPONENT.")
            }
            if (estimatedLog10 < -(MAX_DECIMAL_EXPONENT + 2).toDouble()) {
                throw CalcException(line, col, "numeric underflow: power result is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
            }

            if (isIntExp) {
                val nBig = expStripped.toBigIntegerExact().abs()
                val powMc = MathContext(48 + expOfExponent.coerceAtLeast(0L).toInt() + 6, RoundingMode.HALF_EVEN)
                var acc = BigDecimal.ONE
                for (bit in (nBig.bitLength() - 1) downTo 0) {
                    acc = acc.multiply(acc, powMc)
                    if (nBig.testBit(bit)) {
                        acc = acc.multiply(base, powMc)
                    }
                }
                if (exponent.signum() < 0) {
                    acc = BigDecimal.ONE.divide(acc, powMc)
                }
                return checkAndNormalize(acc.round(WORK_MC), line, col)
            }

            val lnBase = lnWork(baseAbs)
            val prod = exponent.multiply(lnBase, NEAR_ONE_MC).round(WORK_MC)
            val raw = expWork(prod, line, col)
            return checkAndNormalize(raw, line, col)
        }

        private fun evalFunction(name: String, args: List<BigDecimal>, line: Int, col: Int): BigDecimal = when (name) {
            "sqrt" -> {
                val x = args[0]
                if (x.signum() < 0) {
                    throw CalcException(line, col, "math domain error: sqrt(x) requires x >= 0.")
                }
                checkAndNormalize(sqrtWork(x), line, col)
            }
            "abs" -> args[0].abs()
            "round" -> evalRound(args, line, col)
            "floor" -> evalFloor(args[0].round(MC))
            "ceil" -> evalCeil(args[0].round(MC))
            "min" -> {
                var best = args[0]
                for (idx in 1 until args.size) {
                    if (args[idx] < best) best = args[idx]
                }
                best
            }
            "max" -> {
                var best = args[0]
                for (idx in 1 until args.size) {
                    if (args[idx] > best) best = args[idx]
                }
                best
            }
            "sin" -> {
                val x = args[0]
                val (sinVal, _) = sinCosWork(x, line, col)
                val clamped = if (x.signum() != 0 && sinVal.abs() <= x.abs().scaleByPowerOfTen(-44)) BigDecimal.ZERO else sinVal
                checkAndNormalize(clamped, line, col)
            }
            "cos" -> {
                val x = args[0]
                val (_, cosVal) = sinCosWork(x, line, col)
                val clamped = if (x.signum() != 0 && cosVal.abs() <= x.abs().scaleByPowerOfTen(-44)) BigDecimal.ZERO else cosVal
                checkAndNormalize(clamped, line, col)
            }
            "tan" -> {
                val x = args[0]
                if (x.signum() == 0) {
                    BigDecimal.ZERO
                } else {
                    val (sinVal, cosVal) = sinCosWork(x, line, col)
                    val poleBound = x.abs().scaleByPowerOfTen(-33)
                    if (cosVal.abs() <= poleBound) {
                        throw CalcException(line, col, "math domain error: tan(x) is undefined at odd multiples of pi/2.")
                    }
                    val clampedSin = if (sinVal.abs() <= x.abs().scaleByPowerOfTen(-44)) BigDecimal.ZERO else sinVal
                    checkAndNormalize(clampedSin.divide(cosVal, WORK_MC), line, col)
                }
            }
            "ln" -> {
                val x = args[0]
                if (x.signum() <= 0) {
                    throw CalcException(line, col, "math domain error: ln(x) requires x > 0.")
                }
                checkAndNormalize(lnWork(x), line, col)
            }
            "log10" -> {
                val x = args[0]
                if (x.signum() <= 0) {
                    throw CalcException(line, col, "math domain error: log10(x) requires x > 0.")
                }
                checkAndNormalize(log10Work(x), line, col)
            }
            else -> throw CalcException(line, col, "unknown function '$name'.")
        }

        private fun evalRound(args: List<BigDecimal>, line: Int, col: Int): BigDecimal {
            val x = args[0].round(MC)
            if (x.signum() == 0) return BigDecimal.ZERO
            if (args.size == 1) {
                if (x.scale() <= 0) return x
                if (adjustedExponent(x) < -1L) return BigDecimal.ZERO
                return checkAndNormalize(x.setScale(0, RoundingMode.HALF_EVEN).round(MC), line, col)
            }
            val digitsArg = args[1].stripTrailingZeros()
            if (digitsArg.scale() > 0) {
                throw CalcException(line, col, "round(x, digits) requires an integer 'digits' argument.")
            }
            val digits = try {
                digitsArg.intValueExact()
            } catch (_: ArithmeticException) {
                throw CalcException(line, col, "round(x, digits) 'digits' must be between -$MAX_ROUND_DIGITS and $MAX_ROUND_DIGITS.")
            }
            if (digits !in -MAX_ROUND_DIGITS..MAX_ROUND_DIGITS) {
                throw CalcException(line, col, "round(x, digits) 'digits' must be between -$MAX_ROUND_DIGITS and $MAX_ROUND_DIGITS.")
            }
            if (x.scale() <= digits) return x
            if (adjustedExponent(x) < -digits.toLong() - 1L) return BigDecimal.ZERO
            return checkAndNormalize(x.setScale(digits, RoundingMode.HALF_EVEN).round(MC), line, col)
        }

        private fun evalFloor(x: BigDecimal): BigDecimal {
            if (x.signum() == 0 || x.scale() <= 0) return x
            if (adjustedExponent(x) < 0L) {
                return if (x.signum() > 0) BigDecimal.ZERO else MINUS_ONE
            }
            val res = x.setScale(0, RoundingMode.FLOOR)
            return if (res.signum() == 0) BigDecimal.ZERO else res
        }

        private fun evalCeil(x: BigDecimal): BigDecimal {
            if (x.signum() == 0 || x.scale() <= 0) return x
            if (adjustedExponent(x) < 0L) {
                return if (x.signum() > 0) BigDecimal.ONE else BigDecimal.ZERO
            }
            val res = x.setScale(0, RoundingMode.CEILING)
            return if (res.signum() == 0) BigDecimal.ZERO else res
        }
    }

    companion object {
        const val CALCULATE = "calculate"
        private const val PARAM_EXPRESSION = "expression"
        private const val ERROR_SUMMARY = "calculate (error)"

        const val MAX_EXPRESSION_LENGTH = 4_096
        const val MAX_TOKENS = 512
        const val MAX_NESTING_DEPTH = 64
        const val MAX_STATEMENTS = 64
        const val MAX_FUNCTION_ARGS = 64
        const val MAX_EVAL_STEPS = 1_024
        const val MAX_DECIMAL_EXPONENT = 1_000L
        const val MAX_ROUND_DIGITS = 1_000

        private const val MAX_SUMMARY_EXPR_CHARS = 48
        private const val MAX_TRIG_EXPONENT = 24L
        private const val LN10_DOUBLE = 2.302585092994046

        private val MC: MathContext = MathContext.DECIMAL128
        private val WORK_MC: MathContext = MathContext(48, RoundingMode.HALF_EVEN)
        private val NEAR_ONE_MC: MathContext = MathContext(80, RoundingMode.HALF_EVEN)
        private val TRIG_MC: MathContext = MathContext(80, RoundingMode.HALF_EVEN)

        private val TWO: BigDecimal = BigDecimal.valueOf(2L)
        private val FOUR: BigDecimal = BigDecimal.valueOf(4L)
        private val SIXTEEN: BigDecimal = BigDecimal.valueOf(16L)
        private val MINUS_ONE: BigDecimal = BigDecimal.valueOf(-1L)
        private val NEAR_ONE_THRESHOLD: BigDecimal = BigDecimal("1e-12")
        private val NEAR_ONE_LN_BOUND: BigDecimal = BigDecimal("0.1")
        private val SQRT2_BOUND: BigDecimal = BigDecimal("1.41421356")
        private val SERIES_EPSILON: BigDecimal = BigDecimal("1e-52")
        private val MAX_EXP_INPUT: BigDecimal = BigDecimal("2310")

        private val PI_80 = BigDecimal("3.14159265358979323846264338327950288419716939937510582097494459230781640628620899")
        private val TWO_PI_80: BigDecimal = PI_80.multiply(TWO, TRIG_MC)
        private val HALF_PI_80: BigDecimal = PI_80.divide(TWO, TRIG_MC)
        private val QUARTER_PI_80: BigDecimal = PI_80.divide(FOUR, TRIG_MC)

        private val E_60 = BigDecimal("2.718281828459045235360287471352662497757247093699959574966967")
        private val LN2_85 = BigDecimal("0.6931471805599453094172321214581765680755001343602552541206800094933936219696947156058")
        private val LN10_85 = BigDecimal("2.3025850929940456840179914546843642076011014886287729760333279009675726096773524802359")
        private val LN2_WORK: BigDecimal = LN2_85.round(WORK_MC)
        private val LN10_WORK: BigDecimal = LN10_85.round(WORK_MC)
        private val LN10_NEAR_ONE: BigDecimal = LN10_85.round(NEAR_ONE_MC)

        private val PI_WORK: BigDecimal = PI_80.round(WORK_MC)
        private val E_WORK: BigDecimal = E_60.round(WORK_MC)
        val PI_128: BigDecimal = PI_80.round(MC)
        val E_128: BigDecimal = E_60.round(MC)

        private val RESERVED_CONSTANTS = setOf("pi", "e")
        private val BUILTIN_FUNCTIONS = setOf(
            "sqrt", "abs", "round", "floor", "ceil", "min", "max", "sin", "cos", "tan", "ln", "log10",
        )
        private const val SUPPORTED_FUNCTIONS_LIST =
            "sqrt, abs, round, floor, ceil, min, max, sin, cos, tan, ln, log10"

        private val DEFAULT_DEFINITIONS: List<ToolDefinition> = listOf(
            ToolDefinition(
                name = CALCULATE,
                description = "Evaluate a deterministic mathematical expression or multi-line script with 34-digit decimal precision. Supports +, -, *, /, //, %, ** (or ^), parentheses, variable assignments (x = ...), constants (pi, e), and functions (sqrt, abs, round, floor, ceil, min, max, sin, cos, tan, ln, log10).",
                parameters = listOf(
                    ToolParameter(
                        name = PARAM_EXPRESSION,
                        type = "string",
                        description = "Mathematical expression or newline/semicolon-separated statements to evaluate (for example, '(19.95 * 3) * 1.08' or 'r = 7.5\\npi * r**2').",
                        required = true,
                    ),
                ),
            ),
        )

        private fun adjustedExponent(v: BigDecimal): Long =
            if (v.signum() == 0) 0L else v.precision().toLong() - 1L - v.scale().toLong()

        private fun checkAndNormalize(v: BigDecimal, line: Int, col: Int): BigDecimal {
            if (v.signum() == 0) return BigDecimal.ZERO
            val exp = adjustedExponent(v)
            if (exp > MAX_DECIMAL_EXPONENT) {
                throw CalcException(line, col, "numeric overflow: value exceeds 10^$MAX_DECIMAL_EXPONENT.")
            }
            if (exp < -MAX_DECIMAL_EXPONENT) {
                throw CalcException(line, col, "numeric underflow: value is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
            }
            return v
        }

        /**
         * Pure-Kotlin Newton-Raphson square root over [BigDecimal] in 48-digit working precision,
         * avoiding `BigDecimal.sqrt(MathContext)` (which requires Android API 33+).
         */
        internal fun sqrtWork(x: BigDecimal): BigDecimal {
            if (x.signum() == 0) return BigDecimal.ZERO
            val exp = adjustedExponent(x)
            val evenExp = if (exp >= 0L) (exp / 2L) * 2L else ((exp - 1L) / 2L) * 2L
            val scaledX = x.scaleByPowerOfTen((-evenExp).toInt())
            var guess = BigDecimal.valueOf(sqrt(scaledX.toDouble()))
            for (iter in 0 until 8) {
                val next = guess.add(scaledX.divide(guess, WORK_MC), WORK_MC).divide(TWO, WORK_MC)
                if (next.compareTo(guess) == 0) {
                    guess = next
                    break
                }
                guess = next
            }
            return guess.scaleByPowerOfTen((evenExp / 2L).toInt())
        }

        private fun lnNearOne(delta: BigDecimal): BigDecimal {
            if (delta.signum() == 0) return BigDecimal.ZERO
            val y = delta.divide(TWO.add(delta, NEAR_ONE_MC), NEAR_ONE_MC)
            val y2 = y.multiply(y, NEAR_ONE_MC)
            var term = y
            var sum = y
            var k = 1L
            while (k < 70L) {
                term = term.multiply(y2, NEAR_ONE_MC)
                val denom = BigDecimal.valueOf(2L * k + 1L)
                val add = term.divide(denom, NEAR_ONE_MC)
                if (sum.signum() != 0 && add.abs() <= sum.abs().scaleByPowerOfTen(-82)) break
                sum = sum.add(add, NEAR_ONE_MC)
                k++
            }
            return sum.multiply(TWO, NEAR_ONE_MC)
        }

        private fun lnMantissaWork(mantissaIn: BigDecimal): BigDecimal {
            if (mantissaIn.compareTo(BigDecimal.ONE) == 0) return BigDecimal.ZERO
            var m = mantissaIn
            var pow2 = 0
            while (m >= SQRT2_BOUND) {
                m = m.divide(TWO, WORK_MC)
                pow2++
            }
            m = sqrtWork(sqrtWork(m))
            val num = m.subtract(BigDecimal.ONE, WORK_MC)
            val den = m.add(BigDecimal.ONE, WORK_MC)
            val y = num.divide(den, WORK_MC)
            val y2 = y.multiply(y, WORK_MC)
            var term = y
            var sum = y
            var k = 1L
            while (k < 60L) {
                term = term.multiply(y2, WORK_MC)
                val denom = BigDecimal.valueOf(2L * k + 1L)
                val add = term.divide(denom, WORK_MC)
                if (sum.signum() != 0 && add.abs() <= sum.abs().scaleByPowerOfTen(-52)) break
                sum = sum.add(add, WORK_MC)
                k++
            }
            val lnReduced = sum.multiply(TWO, WORK_MC).multiply(FOUR, WORK_MC)
            return if (pow2 == 0) {
                lnReduced
            } else {
                lnReduced.add(LN2_WORK.multiply(BigDecimal.valueOf(pow2.toLong()), WORK_MC), WORK_MC)
            }
        }

        private fun lnWork(x: BigDecimal): BigDecimal {
            val exp10 = adjustedExponent(x)
            if (exp10 == 0L || exp10 == -1L) {
                val delta = x.subtract(BigDecimal.ONE)
                if (delta.abs() <= NEAR_ONE_LN_BOUND) {
                    return lnNearOne(delta)
                }
            }
            val mantissa = x.scaleByPowerOfTen((-exp10).toInt())
            val lnM = lnMantissaWork(mantissa)
            return if (exp10 == 0L) {
                lnM
            } else {
                lnM.add(LN10_WORK.multiply(BigDecimal.valueOf(exp10), WORK_MC), WORK_MC)
            }
        }

        private fun log10Work(x: BigDecimal): BigDecimal {
            val exp10 = adjustedExponent(x)
            if (exp10 == 0L || exp10 == -1L) {
                val delta = x.subtract(BigDecimal.ONE)
                if (delta.abs() <= NEAR_ONE_LN_BOUND) {
                    return lnNearOne(delta).divide(LN10_NEAR_ONE, NEAR_ONE_MC)
                }
            }
            val mantissa = x.scaleByPowerOfTen((-exp10).toInt())
            if (mantissa.compareTo(BigDecimal.ONE) == 0) {
                return BigDecimal.valueOf(exp10)
            }
            val lnM = lnMantissaWork(mantissa)
            return BigDecimal.valueOf(exp10).add(lnM.divide(LN10_WORK, WORK_MC), WORK_MC)
        }

        private fun expWork(x: BigDecimal, line: Int, col: Int): BigDecimal {
            if (x.signum() == 0) return BigDecimal.ONE
            if (x > MAX_EXP_INPUT) {
                throw CalcException(line, col, "numeric overflow: power result exceeds 10^$MAX_DECIMAL_EXPONENT.")
            }
            if (x < MAX_EXP_INPUT.negate()) {
                throw CalcException(line, col, "numeric underflow: power result is smaller than 10^-$MAX_DECIMAL_EXPONENT.")
            }
            val k = x.divide(LN2_WORK, 0, RoundingMode.HALF_EVEN).longValueExact()
            val r = x.subtract(LN2_WORK.multiply(BigDecimal.valueOf(k), WORK_MC), WORK_MC)
            val u = r.divide(SIXTEEN, WORK_MC)
            var term = BigDecimal.ONE
            var sum = BigDecimal.ONE
            var n = 1L
            while (n <= 40L) {
                term = term.multiply(u, WORK_MC).divide(BigDecimal.valueOf(n), WORK_MC)
                if (term.abs() < SERIES_EPSILON) break
                sum = sum.add(term, WORK_MC)
                n++
            }
            var expR = sum
            repeat(4) {
                expR = expR.multiply(expR, WORK_MC)
            }
            if (k == 0L) return expR
            val pow2 = powTwoWork(if (k < 0L) -k else k)
            return if (k > 0L) expR.multiply(pow2, WORK_MC) else expR.divide(pow2, WORK_MC)
        }

        private fun powTwoWork(n: Long): BigDecimal {
            var acc = BigDecimal.ONE
            var base = TWO
            var rem = n
            while (rem > 0L) {
                if ((rem and 1L) != 0L) {
                    acc = acc.multiply(base, WORK_MC)
                }
                rem = rem ushr 1
                if (rem > 0L) {
                    base = base.multiply(base, WORK_MC)
                }
            }
            return acc
        }

        private fun sinCosWork(x: BigDecimal, line: Int, col: Int): Pair<BigDecimal, BigDecimal> {
            if (x.signum() == 0) return BigDecimal.ZERO to BigDecimal.ONE
            if (adjustedExponent(x) > MAX_TRIG_EXPONENT) {
                throw CalcException(
                    line,
                    col,
                    "math domain error: trigonometric argument magnitude exceeds 10^$MAX_TRIG_EXPONENT radians.",
                )
            }
            if (x.abs() <= QUARTER_PI_80) {
                val v = x.abs().round(WORK_MC)
                val sinAbs = sinTaylor(v)
                val cosVal = cosTaylor(v)
                return (if (x.signum() < 0) sinAbs.negate() else sinAbs) to cosVal
            }
            val qCycles = x.divide(TWO_PI_80, 0, RoundingMode.FLOOR)
            var rem = x.subtract(qCycles.multiply(TWO_PI_80, TRIG_MC), TRIG_MC)
            if (rem.signum() < 0) rem = rem.add(TWO_PI_80, TRIG_MC)
            var quadrant = rem.divide(HALF_PI_80, 0, RoundingMode.FLOOR).toInt()
            if (quadrant >= 4) {
                quadrant = 0
                rem = BigDecimal.ZERO
            }
            val u = rem.subtract(HALF_PI_80.multiply(BigDecimal.valueOf(quadrant.toLong()), TRIG_MC), TRIG_MC)
            val swapped: Boolean
            val v: BigDecimal
            if (u > QUARTER_PI_80) {
                swapped = true
                v = HALF_PI_80.subtract(u, TRIG_MC).round(WORK_MC)
            } else {
                swapped = false
                v = u.round(WORK_MC)
            }
            val sinV = sinTaylor(v)
            val cosV = cosTaylor(v)
            val sinU = if (swapped) cosV else sinV
            val cosU = if (swapped) sinV else cosV
            return when (quadrant) {
                0 -> sinU to cosU
                1 -> cosU to sinU.negate()
                2 -> sinU.negate() to cosU.negate()
                else -> cosU.negate() to sinU
            }
        }

        private fun sinTaylor(v: BigDecimal): BigDecimal {
            if (v.signum() == 0) return BigDecimal.ZERO
            val negV2 = v.multiply(v, WORK_MC).negate()
            var term = v
            var sum = v
            var k = 1L
            while (k <= 35L) {
                val denom = (2L * k) * (2L * k + 1L)
                term = term.multiply(negV2, WORK_MC).divide(BigDecimal.valueOf(denom), WORK_MC)
                if (sum.signum() != 0 && term.abs() <= sum.abs().scaleByPowerOfTen(-52)) break
                sum = sum.add(term, WORK_MC)
                k++
            }
            return sum
        }

        private fun cosTaylor(v: BigDecimal): BigDecimal {
            if (v.signum() == 0) return BigDecimal.ONE
            val negV2 = v.multiply(v, WORK_MC).negate()
            var term = BigDecimal.ONE
            var sum = BigDecimal.ONE
            var k = 1L
            while (k <= 35L) {
                val denom = (2L * k - 1L) * (2L * k)
                term = term.multiply(negV2, WORK_MC).divide(BigDecimal.valueOf(denom), WORK_MC)
                if (term.abs() < SERIES_EPSILON) break
                sum = sum.add(term, WORK_MC)
                k++
            }
            return sum
        }

        internal fun formatBigDecimal(value: BigDecimal): String {
            val rounded = value.round(MC)
            if (rounded.signum() == 0) return "0"
            val stripped = rounded.stripTrailingZeros()
            val exp = adjustedExponent(stripped)
            if (exp in -9L..33L) {
                return stripped.toPlainString()
            }
            val signPrefix = if (stripped.signum() < 0) "-" else ""
            val digits = stripped.unscaledValue().abs().toString()
            val mantissa = if (digits.length == 1) {
                digits
            } else {
                "${digits[0]}.${digits.substring(1)}"
            }
            val expPart = if (exp >= 0L) "e+$exp" else "e$exp"
            return "$signPrefix$mantissa$expPart"
        }

        private fun formatSummary(raw: String, formattedResult: String): String {
            val compact = raw.trim()
                .replace("\r\n", "; ")
                .replace('\r', ';')
                .replace('\n', ';')
                .replace(Regex("""\s*;\s*"""), "; ")
                .replace(Regex("""\s+"""), " ")
                .trim(';', ' ')
            val preview = if (compact.length > MAX_SUMMARY_EXPR_CHARS) {
                compact.substring(0, MAX_SUMMARY_EXPR_CHARS) + "..."
            } else {
                compact
            }
            return "Calculated: $preview = $formattedResult"
        }
    }
}
