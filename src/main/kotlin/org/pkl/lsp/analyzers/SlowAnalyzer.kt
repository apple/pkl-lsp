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

  /** A requested analysis of a file. */
  private class Request {
    /** The thread that's running [doAnalyze] for this request, if it's doing so right now. */
    @Volatile var thread: Thread? = null

    fun interrupt() {
      thread?.interrupt()
    }
  }

  /** The latest requested analysis per file. Its identity tells whether an analysis is current. */
  private val requests: MutableMap<URI, Request> = ConcurrentHashMap()

  private val results: MutableMap<URI, List<PklDiagnostic>> = ConcurrentHashMap()

  /** Whether this analyzer has anything to say about [file]. */
  protected open fun appliesTo(file: VirtualFile): Boolean = true

  /**
   * Collect diagnostics of [module], pushing them into [diagnosticsHolder]. May block.
   *
   * Cancelling the analysis interrupts the thread that runs this. Implementations must stop when
   * that happens (blocking calls throw [InterruptedException]), and release what they started, such
   * as child processes.
   */
  protected abstract fun doAnalyze(module: PklModule, diagnosticsHolder: DiagnosticsHolder)

  /** The diagnostics found for [uri] so far. */
  fun getDiagnostics(uri: URI): List<PklDiagnostic> = results[uri].orEmpty()

  /**
   * Cancels analyses of [uri] that haven't completed yet, interrupting one that's running. Keeps
   * the diagnostics found so far.
   */
  fun cancel(uri: URI) {
    synchronized(lock) { requests.remove(uri)?.interrupt() }
  }

  /** Drops the diagnostics of [uri], and cancels analyses of it that haven't completed yet. */
  fun clear(uri: URI) {
    synchronized(lock) {
      requests.remove(uri)?.interrupt()
      results.remove(uri)
    }
  }

  /**
   * Analyzes [uri] in the background, and calls [onResult] when new diagnostics were found.
   *
   * Cancels earlier analyses of [uri].
   */
  fun analyze(uri: URI, onResult: () -> Unit) {
    val file = project.virtualFileManager.get(uri) ?: return
    if (!appliesTo(file)) return
    val request = Request()
    synchronized(lock) {
      requests[uri]?.interrupt()
      requests.put(uri, request)
    }
    try {
      file.getModule().thenAcceptAsync({ module -> run(uri, module, request, onResult) }, executor)
    } catch (_: RejectedExecutionException) {
      // disposed
    }
  }

  private fun run(uri: URI, module: PklModule?, request: Request, onResult: () -> Unit) {
    synchronized(lock) {
      if (requests[uri] !== request) return
      request.thread = Thread.currentThread()
    }
    try {
      val holder = DiagnosticsHolder()
      if (module != null) doAnalyze(module, holder)
      synchronized(lock) {
        if (requests[uri] !== request) return
        results[uri] = holder.diagnostics
      }
      onResult()
    } catch (e: Exception) {
      // cancelled analyses are expected to end with an exception; that isn't worth a warning
      if (requests[uri] === request) {
        logger.warn("Failed to analyze $uri: ${e.stackTraceToString()}")
      }
    } finally {
      synchronized(lock) { request.thread = null }
      // an interrupt that arrived too late to matter must not leak into the next analysis
      Thread.interrupted()
    }
  }

  override fun dispose() {
    // Not `close()`, which would wait for an analysis that is stuck on a process.
    executor.shutdownNow()
  }
}
