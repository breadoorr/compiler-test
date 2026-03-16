package org.example.compiler

import MiniKotlinBaseVisitor
import MiniKotlinParser

class MiniKotlinCompiler : MiniKotlinBaseVisitor<String>() {

    private var nextArgId = 0

    private fun nextArg(): String = "arg${nextArgId++}"

    private fun mapType(type: String?): String {
        return when (type) {
            "Int" -> "Integer"
            "Boolean" -> "Boolean"
            "String" -> "String"
            "Unit" -> "Void"
            else -> "Object"
        }
    }

    override fun visitProgram(ctx: MiniKotlinParser.ProgramContext): String {
        val funcs = ctx.functionDeclaration().joinToString("\n\n") { visit(it) }
        return funcs
    }

    fun compile(program: MiniKotlinParser.ProgramContext, className: String = "MiniProgram"): String {
        val body = visit(program)
        return """
            import java.util.*;

            public class $className {
                $body
            }
        """.trimIndent()
    }

    override fun visitFunctionDeclaration(ctx: MiniKotlinParser.FunctionDeclarationContext): String {
        val name = ctx.IDENTIFIER().text
        val returnType = mapType(ctx.type().text)
        val params = ctx.parameterList()?.parameter()?.joinToString(", ") {
            "${mapType(it.type().text)} ${it.IDENTIFIER().text}"
        } ?: ""

        if (name == "main") {
            // Original main to satisfy JVM
            val mainWrapper = """
                public static void main(String[] args) {
                    main((arg0) -> {
                    });
                }
            """.trimIndent()

            // CPS version of main
            val body = translateStatements(ctx.block().statement(), "{}")
            return """
                $mainWrapper
                
                @SuppressWarnings("unchecked")
                public static void main(Continuation<$returnType> __continuation) {
                    $body
                }
            """.trimIndent()
        } else {
            val body = translateStatements(ctx.block().statement(), "__continuation.accept(null); return;")
            val sep = if (params.isEmpty()) "" else ", "
            return """
                @SuppressWarnings("unchecked")
                public static void $name($params$sep Continuation<$returnType> __continuation) {
                    $body
                }
            """.trimIndent()
        }
    }

    private fun translateStatements(statements: List<MiniKotlinParser.StatementContext>, onFinish: String, capturedVars: Set<String> = emptySet()): String {
        if (statements.isEmpty()) return onFinish

        val first = statements.first()
        val rest = statements.drop(1)

        return when {
            first.variableDeclaration() != null -> {
                val decl = first.variableDeclaration()
                val name = decl.IDENTIFIER().text
                val type = mapType(decl.type().text)
                translateExpression(decl.expression()) { exprResult ->
                    """
                    $type $name = $exprResult;
                    ${translateStatements(rest, onFinish, capturedVars + name)}
                    """.trimIndent()
                }
            }
            first.variableAssignment() != null -> {
                val assign = first.variableAssignment()
                val name = assign.IDENTIFIER().text
                translateExpression(assign.expression()) { exprResult ->
                    """
                    $name = $exprResult;
                    ${translateStatements(rest, onFinish, capturedVars)}
                    """.trimIndent()
                }
            }
            first.returnStatement() != null -> {
                val ret = first.returnStatement()
                if (ret.expression() != null) {
                    translateExpression(ret.expression()) { exprResult ->
                        "__continuation.accept($exprResult); return;"
                    }
                } else {
                    "__continuation.accept(null); return;"
                }
            }
            first.ifStatement() != null -> {
                val ifStat = first.ifStatement()
                translateExpression(ifStat.expression()) { condResult ->
                    val thenBody = translateStatements(ifStat.block(0).statement(), translateStatements(rest, onFinish, capturedVars), capturedVars)
                    val elseBody = if (ifStat.block().size > 1) {
                        translateStatements(ifStat.block(1).statement(), translateStatements(rest, onFinish, capturedVars), capturedVars)
                    } else {
                        translateStatements(rest, onFinish, capturedVars)
                    }
                    """
                    if ($condResult) {
                        $thenBody
                    } else {
                        $elseBody
                    }
                    """.trimIndent()
                }
            }
            first.whileStatement() != null -> {
                val whileStat = first.whileStatement()
                val restBody = translateStatements(rest, onFinish, capturedVars)

                """
                new Object() {
                    void run() {
                        ${translateExpression(whileStat.expression()) { condResult ->
                            val body = translateStatements(whileStat.block().statement(), "run();", capturedVars)
                            """
                            if ($condResult) {
                                $body
                            } else {
                                $restBody
                            }
                            """.trimIndent()
                        }}
                    }
                }.run();
                """.trimIndent()
            }
            first.expression() != null -> {
                translateExpression(first.expression()) {
                    translateStatements(rest, onFinish, capturedVars)
                }
            }
            else -> translateStatements(rest, onFinish, capturedVars)
        }
    }

    private fun translateExpression(expr: MiniKotlinParser.ExpressionContext, continuation: (String) -> String): String {
        return when (expr) {
            is MiniKotlinParser.PrimaryExprContext -> continuation(visit(expr.primary()))
            is MiniKotlinParser.FunctionCallExprContext -> {
                val name = expr.IDENTIFIER().text
                val args = expr.argumentList().expression()
                translateExpressionList(args) { argResults ->
                    val argStr = argResults.joinToString(", ")
                    val resultVar = nextArg()
                    val sep = if (argStr.isEmpty()) "" else ", "
                    val callPrefix = if (name == "println") "Prelude." else ""
                    """
                    $callPrefix$name($argStr$sep ($resultVar) -> {
                        ${continuation(resultVar)}
                    });
                    """.trimIndent()
                }
            }
            is MiniKotlinParser.AddSubExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left ${expr.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.MulDivExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left ${expr.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.ComparisonExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left ${expr.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.EqualityExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left ${expr.getChild(1).text} $right)")
                    }
                }
            }
            is MiniKotlinParser.AndExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left && $right)")
                    }
                }
            }
            is MiniKotlinParser.OrExprContext -> {
                translateExpression(expr.expression(0)) { left ->
                    translateExpression(expr.expression(1)) { right ->
                        continuation("($left || $right)")
                    }
                }
            }
            is MiniKotlinParser.NotExprContext -> {
                translateExpression(expr.expression()) { res ->
                    continuation("(!$res)")
                }
            }
            else -> continuation("/* unsupported expr */")
        }
    }

    private fun translateExpressionList(exprs: List<MiniKotlinParser.ExpressionContext>, continuation: (List<String>) -> String): String {
        if (exprs.isEmpty()) return continuation(emptyList())
        return translateExpression(exprs.first()) { firstResult ->
            translateExpressionList(exprs.drop(1)) { restResults ->
                continuation(listOf(firstResult) + restResults)
            }
        }
    }

    override fun visitIntLiteral(ctx: MiniKotlinParser.IntLiteralContext): String = ctx.INTEGER_LITERAL().text
    override fun visitStringLiteral(ctx: MiniKotlinParser.StringLiteralContext): String = ctx.STRING_LITERAL().text
    override fun visitBoolLiteral(ctx: MiniKotlinParser.BoolLiteralContext): String = ctx.BOOLEAN_LITERAL().text
    override fun visitIdentifierExpr(ctx: MiniKotlinParser.IdentifierExprContext): String = ctx.IDENTIFIER().text
    override fun visitParenExpr(ctx: MiniKotlinParser.ParenExprContext): String = "(${visit(ctx.expression())})"
}
