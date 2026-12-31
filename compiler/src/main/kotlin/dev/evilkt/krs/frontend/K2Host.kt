@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.evilkt.krs.frontend

import dev.evilkt.kcore.compiler.Diagnostic as K2Diagnostic
import dev.evilkt.kcore.compiler.ModuleInput
import dev.evilkt.kcore.compiler.Source
import dev.evilkt.kcore.compiler.Span
import dev.evilkt.kcore.k2.NativeCompiler
import dev.evilkt.kcore.k2.NativeFrontend
import dev.evilkt.kcore.k2.NativeSession
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.Program
import dev.evilkt.krs.interop.Bindings
import dev.evilkt.krs.interop.HEADER
import dev.evilkt.krs.interop.invalidContract
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.fir.FirDiagnosticsCompilerResultsReporter
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.pipeline.ArgumentsPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.jvm.*
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.util.PerformanceManager
import java.io.File
import java.nio.file.Files

internal const val TASK_HEADER = "<krs>/Tasks.kt"
internal const val PLATFORM_HEADER = "<krs>/Platform.kt"
internal const val ADT_HEADER = "<krs>/Adt.kt"
private val nativeHeader = Source(ADT_HEADER, """
    package rust
    class RustBox<T> private constructor() { external fun unbox(): T }
    class RustResult<T,E> private constructor() {
        external fun isOk(): Boolean
        external fun unwrapOr(default: T): T
        external fun errorOr(default: E): E
        external fun intoResult(message: String): Result<T>
    }
    class RustMap<K,V> private constructor() {
        external operator fun get(key: K): V?
        external fun insert(key: K, value: V): V?
    }
""".trimIndent())
private val platformHeader = Source(PLATFORM_HEADER, """
    package krs.platform
    class TextFile private constructor() : AutoCloseable {
        external fun readText(): String
        override fun close() = Unit
    }
    external fun openText(path: String): TextFile
    external fun readText(path: String): String
    external fun writeText(path: String, text: String)
    external fun joinPath(parent: String, child: String): String
    external fun environment(name: String): String
    external fun epochMillis(): Long
    external fun monotonicNanos(): Long
    external fun randomInt(bound: Int): Int
""".trimIndent())
private val taskHeader = Source(TASK_HEADER, """
    package krs.concurrent
    suspend fun yieldNow(): Unit = error("compiler intrinsic")
    fun runTask(block: suspend () -> Unit): Boolean = error("compiler intrinsic")
    fun runTask(cancelAfter: Int, block: suspend () -> Unit): Boolean = error("compiler intrinsic")
    fun runMigrating(block: suspend () -> Unit): Boolean = error("compiler intrinsic")
    fun runMigrating(cancelAfter: Int, block: suspend () -> Unit): Boolean = error("compiler intrinsic")
    fun moveToWorker(block: () -> Unit): Unit = error("compiler intrinsic")
    fun scopedWorker(block: () -> Unit): Unit = error("compiler intrinsic")
""".trimIndent())

internal fun analyze(sources: List<SourceFile>, bindings: Bindings?, diagnostics: MutableList<Diagnostic>,
    sdkProbe: ((IrModuleFragment, Map<String, SourceIndex>) -> Unit)? = null): Program? {
    if (sources.any { it.path.startsWith("<krs>/") }) invalidContract("Reserved source path")
    val headers = if (sdkProbe != null) emptyList() else listOfNotNull(bindings?.header(), taskHeader, platformHeader, nativeHeader.takeIf { bindings?.cargo != null }) +
        bindings?.moduleHeaders().orEmpty() + dev.evilkt.krs.stdlib.StandardLibrary.headers
    val userFiles = sources.map(::SourceIndex)
    val input = ModuleInput("krs", "krs", userFiles.map { Source(it.path, it.text) })
    val indexes = (userFiles + headers.map { SourceIndex(SourceFile(it.path, it.text)) }).associateBy { it.path }
    val directory = Files.createTempDirectory("krs-frontend-").toFile()
    try {
        // A buffer name is never used as an output path. Separate duplicate basenames.
        val paths = indexes.values.mapIndexed { i, source ->
            val file = directory.resolve(if (sdkProbe != null) "Probe$i.kt" else "$i/Source.kt").canonicalFile
            file.parentFile.mkdirs()
            file.writeText(source.text)
            file.path to source
        }.toMap()
        var program: Program? = null
        val host = NativeCompiler<IrModuleFragment> { request, stubs, session ->
            compile(paths, directory, session, sdkProbe != null) { files ->
                if (bindings != null) {
                    if (bindings.cargo != null) for (file in files) {
                        val path = paths[file.sourceFile?.path]?.path ?: continue
                        if (path == HEADER || path == TASK_HEADER) continue
                        file.accept(object : FirVisitorVoid() {
                            override fun visitElement(element: FirElement) {
                                if (element is FirResolvedTypeRef) {
                                    val at = element.source
                                    val target = element.coneType.classId?.asSingleFqName()?.asString()
                                    if (at != null && target != null && at.kind == org.jetbrains.kotlin.KtRealSourceElementKind)
                                        bindings.typeUse(Span(path, at.startOffset, at.endOffset), target)
                                }
                                element.acceptChildren(this)
                            }
                        })
                    }
                    session.project(bindings, request, stubs)
                }
            }
        }
        val frontend = NativeFrontend(host) { ir, facts ->
            if (sdkProbe == null) program = lower(ir, paths, bindings, facts.external)
            else sdkProbe(ir, paths)
        }
        val result = frontend.analyze(input, headers)
        for (d in result.diagnostics) {
            val site = d.span?.let { indexes[it.path]?.span(it.start, it.end) }
            diagnostics += Diagnostic(Stage.K2, d.code ?: "KRS-K2", d.message, site,
                severity = if (d.error) Severity.ERROR else Severity.WARNING)
        }
        return program
    } finally {
        directory.deleteRecursively()
    }
}

private fun compile(
    paths: Map<String, SourceIndex>,
    directory: File,
    session: NativeSession<IrModuleFragment>,
    library: Boolean,
    project: (List<FirFile>) -> Unit,
) {
    val disposable = Disposer.newDisposable()
    try {
        val messages = Messages(paths)
        val collector = GroupingMessageCollector(messages, false, false)
        val args = K2JVMCompilerArguments().apply {
            freeArgs = paths.keys.toList()
            moduleName = "krs"
            noStdlib = true
            noReflect = true
            classpath = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).path
            if (library) {
                allowKotlinPackage = true
                friendPaths = arrayOf(classpath!!)
                optIn = arrayOf("kotlin.ExperimentalUnsignedTypes", "kotlin.ExperimentalStdlibApi",
                    "kotlin.contracts.ExperimentalContracts", "kotlin.ExperimentalMultiplatform",
                    "kotlin.io.encoding.ExperimentalEncodingApi", "kotlin.time.ExperimentalTime")
            }
            destination = directory.resolve("unused").path
            jvmTarget = "21"
            renderInternalDiagnosticNames = true
        }
        val performance = object : PerformanceManager(JvmPlatforms.defaultJvmPlatform, "krs") {}
        val configuration = JvmConfigurationPipelinePhase.executePhase(
            ArgumentsPipelineArtifact(args, Services.EMPTY, disposable, collector, performance)
        )
        val config = configuration.configuration
        val registrars = session.registrars()
        if (registrars.isNotEmpty()) with(requireNotNull(config.extensionsStorage)) {
            registrars.forEach { FirExtensionRegistrarAdapter.registerExtension(it) }
        }
        val issues = config.get(CLIConfigurationKeys.DIAGNOSTICS_COLLECTOR)
        val fir = JvmFrontendPipelinePhase.executePhase(configuration)
        val ir = if (fir != null && issues?.hasErrors != true && !collector.hasErrors()) {
            val files = fir.frontendOutput.outputs.flatMap { it.fir }
            session.capture(files) { file ->
                paths[file.sourceFile?.path]?.path
            }
            project(files)
            // This is raw IR. Do not enter JVM lowering or generate bytecode.
            JvmFir2IrPipelinePhase.executePhase(fir)?.result?.irModuleFragment
        } else null
        if (issues != null) FirDiagnosticsCompilerResultsReporter.reportToMessageCollector(issues, collector, true)
        collector.flush()
        messages.all.forEach(session::report)
        if (messages.hasErrors()) return
        if (ir == null) session.report(K2Diagnostic("K2 did not produce IR", true))
        else session.deliver(ir)
    } finally {
        Disposer.dispose(disposable)
    }
}

private class Messages(private val paths: Map<String, SourceIndex>) : MessageCollector {
    val all = mutableListOf<K2Diagnostic>()
    override fun clear() = all.clear()
    override fun hasErrors() = all.any { it.error }
    override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
        if (!severity.isError && !severity.isWarning) return
        val span = location?.let { at ->
            val source = paths[at.path] ?: return@let null
            val start = source.offset(at.line, at.column) ?: return@let null
            val end = source.offset(at.lineEnd, at.columnEnd) ?: minOf(start + 1, source.text.length)
            Span(source.path, start, end)
        }
        val code = Regex("^\\[([A-Z_0-9]+)] ").find(message)?.groupValues?.get(1)
        all += K2Diagnostic(if (code == null) message else message.removePrefix("[$code] "), severity.isError, span, code)
    }
}
