/*
 * Copyright © 2026 Apple Inc. and the Pkl project authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.pkl.lsp.analyzers

import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import org.pkl.lsp.Component
import org.pkl.lsp.Project
import org.pkl.lsp.VirtualFile
import org.pkl.lsp.ast.PklModule

/**
 * Builds [PklDiagnostic]s for a whole module, off the calling thread.
 *
 * Use this for analyses that block (e.g., on child processes) and so can't take part in
 * `DiagnosticsManager.getDiagnostics`. The body of [doAnalyze] runs on a dedicated thread of this
 * analyzer; analyses of one analyzer run one at a time.
 *
 * Results are kept per file, and are only valid until the file is [clear]ed (because it changed).
 * Analyses that were requested before a [cancel] or [clear], or before a newer [analyze] of the
 * same file, never show up in the results.
 */
abstract class SlowAnalyzer(project: Project) : Component(project) {
  private val executor by lazy {
    val factory =
      Thread.ofPlatform()
        .daemon(true)
        .name("pkl-lsp-slow-analyzer-${this::class.simpleName}")
        .factory()
    Executors.newSingleThreadExecutor(factory)
  }

  private val lock = Any()

  /** The latest requested analysis per file. Its identity tells whether an analysis is current. */
  private val requests: MutableMap<URI, Any> = ConcurrentHashMap()

  private val results: MutableMap<URI, List<PklDiagnostic>> = ConcurrentHashMap()

  /** Whether this analyzer has anything to say about [file]. */
  protected open fun appliesTo(file: VirtualFile): Boolean = true

  /** Collect diagnostics of [module], pushing them into [diagnosticsHolder]. May block. */
  protected abstract fun doAnalyze(module: PklModule, diagnosticsHolder: DiagnosticsHolder)

  /** The diagnostics found for [uri] so far. */
  fun getDiagnostics(uri: URI): List<PklDiagnostic> = results[uri].orEmpty()

  /** Cancels analyses of [uri] that haven't completed yet. Keeps the diagnostics found so far. */
  fun cancel(uri: URI) {
    synchronized(lock) { requests.remove(uri) }
  }

  /** Drops the diagnostics of [uri], and cancels analyses of it that haven't completed yet. */
  fun clear(uri: URI) {
    synchronized(lock) {
      requests.remove(uri)
      results.remove(uri)
    }
  }

  /**
   * Analyzes [uri] in the background, and calls [onResult] when new diagnostics were found.
   *
   * [onResult] is called on the analyzer's thread, and not if the analysis got superseded or
   * cleared.
   */
  fun analyze(uri: URI, onResult: () -> Unit) {
    val file = project.virtualFileManager.get(uri) ?: return
    if (!appliesTo(file)) return
    // Register before scheduling, so a `clear` that happens while this is still queued is seen.
    val request = Any()
    synchronized(lock) { requests[uri] = request }
    try {
      file.getModule().thenAcceptAsync({ module -> run(uri, module, request, onResult) }, executor)
    } catch (_: RejectedExecutionException) {
      // disposed
    }
  }

  private fun run(uri: URI, module: PklModule?, request: Any, onResult: () -> Unit) {
    if (requests[uri] !== request) return
    try {
      val holder = DiagnosticsHolder()
      if (module != null) doAnalyze(module, holder)
      synchronized(lock) {
        if (requests[uri] !== request) return
        results[uri] = holder.diagnostics
      }
      onResult()
    } catch (e: Exception) {
      logger.warn("Failed to analyze $uri: ${e.stackTraceToString()}")
    }
  }

  override fun dispose() {
    // Not `close()`, which would wait for an analysis that is stuck on a process.
    executor.shutdownNow()
  }
}
