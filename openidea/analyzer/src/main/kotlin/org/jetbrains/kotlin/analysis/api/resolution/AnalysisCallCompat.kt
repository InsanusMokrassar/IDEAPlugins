@file:OptIn(org.jetbrains.kotlin.analysis.api.KaExperimentalApi::class)

package org.jetbrains.kotlin.analysis.api.resolution

/** Standalone-only name bridge, keeping the shared IDEA resolver unchanged. */
typealias KaSimpleCall<S, C> = KaSingleCall<S, C>
