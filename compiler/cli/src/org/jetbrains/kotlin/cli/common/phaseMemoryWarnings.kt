/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.cli.common

import org.jetbrains.kotlin.cli.common.arguments.CommonCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.util.PerformanceManager

/**
 * Warns when the memory used by each phase, reported with `-Xdetailed-perf`, is missing or unreliable.
 * Called once per compilation by the code that measures it, see [PerformanceManager.measureCompilation].
 *
 * @param backendThreads the number of threads the backend runs in.
 */
fun MessageCollector.reportPhaseMemoryWarnings(arguments: CommonCompilerArguments, backendThreads: Int) {
    if (!arguments.detailedPerf || !arguments.reportPerf && arguments.dumpPerf == null) return
    if (!PerformanceManager.isMemoryTrackingSupported) {
        report(
            CompilerMessageSeverity.WARNING,
            "The memory used by each phase is not reported because the Java runtime lacks Java Flight Recorder (the 'jdk.jfr' module)."
        )
    } else if (backendThreads > 1) {
        report(
            CompilerMessageSeverity.WARNING,
            "The heap peaks and garbage collections reported for the backend phases overlap because '-Xbackend-threads' runs them " +
                    "in parallel: each phase counts those of the whole process while it runs, so a garbage collection is counted " +
                    "once for each phase running at that time. The allocated memory is measured per thread and is not affected."
        )
    }
}
