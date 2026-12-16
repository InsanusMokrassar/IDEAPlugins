package org.jetbrains.kotlin.analysis.api.session

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.psi.KtElement

/** Lint 32.5.1 exposes the receiver-based entry point; IDEA 263 uses a context parameter. */
inline fun <R> analyze(element: KtElement, action: context(KaSession) () -> R): R =
    org.jetbrains.kotlin.analysis.api.analyze(element) { action(this) }
