package dev.inmo.idea.koin.dependency.navigation

import org.jetbrains.kotlin.psi.*

internal fun KtCallExpression.calleeName(): String? = (calleeExpression as? KtNameReferenceExpression)?.getReferencedName()

/** Deliberately bounded: no control flow, loops, multiple statements or arbitrary data-flow guessing. */
internal fun KtNamedFunction.forwardedCall(): KtCallExpression? {
    return bodyExpression.forwardedCall()
}

internal fun KtProperty.forwardedCall(): KtCallExpression? = getter?.bodyExpression.forwardedCall()

private fun KtExpression?.forwardedCall(): KtCallExpression? {
    val body = this ?: return null
    val expression = when (body) {
        is KtBlockExpression -> (body.statements.singleOrNull() as? KtReturnExpression)?.returnedExpression
        else -> body
    }
    return expression.asCall()
}

internal fun KtExpression?.asCall(): KtCallExpression? = when (this) {
    is KtCallExpression -> this
    is KtQualifiedExpression -> selectorExpression as? KtCallExpression
    is KtParenthesizedExpression -> expression.asCall()
    else -> null
}
