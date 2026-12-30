/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The desktop updater's pure part (JDK + kotlinx.serialization only, so CI compiles it with
 * FixDeltaApplier.kt alone and replays every delta with it: fix/ci/DesktopUpdateCheck.kt).
 * Format and flow: docs/desktop-updates.md.
 *
 * A desktop-vN release carries desktop-update.json (every file of the app folder with size and
 * SHA-256, the full packages, and deltas from earlier desktop releases), signed with Ed25519
 * (desktop-update.json.sig, the key below is the only one accepted), plus one
 * SimpMusic-Fix-Desktop-N-from-M.smfxd per delta: a zip holding delta.json and one SMFXDLT2 patch
 * (the Android updater's format, FixDeltaApplier) per changed or new file.
 *
 * Staging never touches the installed app: new files are built into a folder beside it and each is
 * checked against the signed manifest. Swapping them in happens after the app exits (the helper in
 * DesktopFixUpdater), with the replaced files kept as a rollback copy.
 */

package com.maxrave.simpmusic.fix.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.ZipFile

class DeltaMismatchException(
    message: String,
) : Exception(message)

object DesktopUpdateCore {
    /** Ed25519 public key (raw, base64) of the desktop release signer; the private half never ships. */
    const val PUBLIC_KEY_B64 = "MiHmvP+cfAfZZiMLyELxuoNt/PI2uDykz4vnf5DI+bI="
    const val MANIFEST_NAME = "desktop-update.json"
    const val SIGNATURE_NAME = "desktop-update.json.sig"
    const val TAG_PREFIX = "desktop-v"

    private val json = Json { ignoreUnknownKeys = true }

    data class FileEntry(
        val path: String,
        val size: Long,
        val sha256: String,
    )

    data class Asset(
        val name: String,
        val size: Long,
        val sha256: String,
    )

    data class DeltaRef(
        val from: Int,
        val name: String,
        val size: Long,
        val sha256: String,
        val fromTreeSha256: String?,
    )

    data class Manifest(
        val number: Int,
        val tag: String,
        /** The app folder's name inside the portable zip ("SimpMusic Fix"). */
        val root: String,
        val files: List<FileEntry>,
        val zip: Asset,
        val msi: Asset?,
        val deltas: List<DeltaRef>,
    )

    /** Files to move from the staging folder into the app folder, and files to remove from it. */
    data class Plan(
        val replace: List<FileEntry>,
        val delete: List<String>,
    ) {
        val bytes: Long get() = replace.sumOf { it.size }
    }

    fun verifySignature(
        data: ByteArray,
        signatureText: String,
        publicKeyB64: String = PUBLIC_KEY_B64,
    ): Boolean =
        runCatching {
            val raw = Base64.getDecoder().decode(publicKeyB64.trim())
            require(raw.size == 32)
            // X.509 SubjectPublicKeyInfo for Ed25519 = fixed 12-byte prefix + the raw key.
            val der = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + raw
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
            val sig = Base64.getDecoder().decode(signatureText.trim())
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(data)
                verify(sig)
            }
        }.getOrDefault(false)

    fun parseManifest(bytes: ByteArray): Manifest {
        val o = json.parseToJsonElement(bytes.decodeToString()).jsonObject
        require(o["format"]?.jsonPrimitive?.intOrNull == 1) { "unknown manifest format" }
        fun asset(x: JsonObject?): Asset? =
            x?.let {
                Asset(
                    name = it["name"]!!.jsonPrimitive.content,
                    size = it["size"]!!.jsonPrimitive.longOrNull ?: -1,
                    sha256 = it["sha256"]!!.jsonPrimitive.content.lowercase(),
                )
            }
        val full = o["full"]?.jsonObject
        return Manifest(
            number = o["number"]!!.jsonPrimitive.intOrNull ?: error("no number"),
            tag = o["tag"]!!.jsonPrimitive.content,
            root = safeName(o["root"]!!.jsonPrimitive.content),
            files =
                (o["files"] as JsonArray).map {
                    val f = it.jsonObject
                    FileEntry(
                        safeRel(f["path"]!!.jsonPrimitive.content),
                        f["size"]!!.jsonPrimitive.longOrNull ?: error("size"),
                        f["sha256"]!!.jsonPrimitive.content.lowercase(),
                    )
                },
            zip = asset(full?.get("zip") as? JsonObject) ?: error("no full zip"),
            msi = asset(full?.get("msi") as? JsonObject),
            deltas =
                (o["deltas"] as? JsonArray).orEmpty().map {
                    val d = it.jsonObject
                    DeltaRef(
                        from = d["from"]!!.jsonPrimitive.intOrNull ?: error("from"),
                        name = safeName(d["name"]!!.jsonPrimitive.content),
                        size = d["size"]!!.jsonPrimitive.longOrNull ?: -1,
                        sha256 = d["sha256"]!!.jsonPrimitive.content.lowercase(),
                        fromTreeSha256 = d["fromTreeSha256"]?.jsonPrimitive?.contentOrNull,
                    )
                },
        )
    }

    /** "app/x.jar" style: forward slashes, no "..", no absolute or drive paths. */
    fun safeRel(path: String): String {
        val ok =
            path.isNotEmpty() && !path.startsWith("/") && !path.contains('\\') && !path.contains(':') &&
                path.split('/').none { it.isEmpty() || it == "." || it == ".." }
        if (!ok) throw DeltaMismatchException("unsafe path in update: $path")
        return path
    }

    private fun safeName(name: String): String {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains(':') || name == "." || name == "..") {
            throw DeltaMismatchException("unsafe name in update: $name")
        }
        return name
    }

    fun treeSha(files: List<FileEntry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        files.sortedBy { it.path }.forEach { md.update("${it.path}\t${it.size}\t${it.sha256}\n".toByteArray()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val b = ByteArray(1 shl 16)
            while (true) {
                val n = i.read(b)
                if (n < 0) break
                md.update(b, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verify(
        f: File,
        e: FileEntry,
    ) {
        if (!f.isFile || f.length() != e.size || sha256(f) != e.sha256) {
            throw DeltaMismatchException("rebuilt ${e.path} does not match the signed manifest")
        }
    }

    /** Every regular file under [root], as manifest-style relative paths. */
    fun listTree(root: File): List<String> =
        root
            .walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toList()

    /**
     * Builds the new version's changed and new files into [stage] from the installed app in [root]
     * and the delta archive. Every file the delta does not touch must already match the manifest
     * (size + SHA-256), and every rebuilt one must too; otherwise [DeltaMismatchException] and the
     * caller falls back to the full download.
     */
    fun stageDelta(
        root: File,
        delta: File,
        m: Manifest,
        stage: File,
        check: () -> Unit = {},
        onFile: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Plan {
        stage.deleteRecursively()
        stage.mkdirs()
        val tmp = File(stage, ".patch.tmp")
        val empty = File(stage, ".empty.tmp").apply { writeBytes(ByteArray(0)) }
        val byPath = m.files.associateBy { it.path }
        val produced = mutableListOf<FileEntry>()
        val deletes = mutableListOf<String>()
        try {
            ZipFile(delta).use { zip ->
                val d = json.parseToJsonElement(zip.getInputStream(zip.getEntry("delta.json") ?: throw DeltaMismatchException("delta.json missing")).use { it.readBytes() }.decodeToString()).jsonObject
                if (d["format"]?.jsonPrimitive?.intOrNull != 1) throw DeltaMismatchException("unknown delta format")
                if (d["to"]?.jsonPrimitive?.intOrNull != m.number) throw DeltaMismatchException("delta is for another release")
                val ops = d["ops"] as JsonArray
                ops.forEachIndexed { i, el ->
                    check()
                    val op = el.jsonObject
                    val kind = op["op"]!!.jsonPrimitive.content
                    val path = safeRel(op["path"]!!.jsonPrimitive.content)
                    if (kind == "delete") {
                        if (path in byPath) throw DeltaMismatchException("delta deletes a file the release keeps: $path")
                        deletes += path
                        return@forEachIndexed
                    }
                    val want = byPath[path] ?: throw DeltaMismatchException("delta writes a file the manifest doesn't list: $path")
                    val out = File(stage, path).apply { parentFile.mkdirs() }
                    val base =
                        when (kind) {
                            "add" -> empty
                            "patch", "copy" -> {
                                val b = File(root, safeRel(op["base"]!!.jsonPrimitive.content))
                                val bs = op["baseSha256"]!!.jsonPrimitive.content.lowercase()
                                if (!b.isFile || sha256(b) != bs) throw DeltaMismatchException("installed ${b.name} is not the file this patch was made from")
                                b
                            }
                            else -> throw DeltaMismatchException("unknown op $kind")
                        }
                    if (kind == "copy") {
                        base.copyTo(out, overwrite = true)
                    } else {
                        val entry = zip.getEntry(op["entry"]!!.jsonPrimitive.content) ?: throw DeltaMismatchException("patch entry missing for $path")
                        zip.getInputStream(entry).use { input -> tmp.outputStream().use { input.copyTo(it, 256 * 1024) } }
                        FixDeltaApplier.apply(base, tmp, out, check)
                    }
                    verify(out, want)
                    produced += want
                    onFile(i + 1, ops.size)
                }
            }
            // Untouched files must be exactly the ones the release expects.
            val producedPaths = produced.map { it.path }.toHashSet()
            for (e in m.files) {
                if (e.path in producedPaths) continue
                check()
                val f = File(root, e.path)
                if (!f.isFile || f.length() != e.size || sha256(f) != e.sha256) {
                    throw DeltaMismatchException("installed ${e.path} differs from the release this patch expects")
                }
            }
        } finally {
            tmp.delete()
            empty.delete()
        }
        return Plan(produced, deletes)
    }

    /**
     * Unpacks the full portable zip into [stage] (only files the manifest lists, each checked). The
     * plan replaces every file and removes app files ([root]/app, [root]/runtime) the release no
     * longer has.
     */
    fun stageFull(
        root: File,
        zipFile: File,
        m: Manifest,
        stage: File,
        check: () -> Unit = {},
        onFile: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Plan {
        stage.deleteRecursively()
        stage.mkdirs()
        ZipFile(zipFile).use { zip ->
            m.files.forEachIndexed { i, e ->
                check()
                val entry = zip.getEntry("${m.root}/${e.path}") ?: throw DeltaMismatchException("${e.path} missing from the full download")
                val out = File(stage, e.path).apply { parentFile.mkdirs() }
                zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it, 256 * 1024) } }
                verify(out, e)
                onFile(i + 1, m.files.size)
            }
        }
        val keep = m.files.map { it.path }.toHashSet()
        val deletes =
            listTree(root).filter { p -> p !in keep && (p.startsWith("app/") || p.startsWith("runtime/")) }
        return Plan(m.files, deletes)
    }

    /**
     * The plan for the helper: "R\t<sha256>\t<size>\t<path>" per file to move in, "D\t<path>" per
     * file to remove. UTF-8 without BOM, '\n' line ends.
     */
    fun writePlan(
        plan: Plan,
        file: File,
    ) {
        file.parentFile?.mkdirs()
        file.writeText(
            buildString {
                plan.replace.forEach { append("R\t${it.sha256}\t${it.size}\t${it.path}\n") }
                plan.delete.forEach { append("D\t$it\n") }
            },
        )
    }

    /** What the helper does, in Kotlin (CI replays it on a copy of the old app folder). */
    fun applyPlanByCopy(
        root: File,
        stage: File,
        plan: Plan,
    ) {
        plan.replace.forEach { e -> File(stage, e.path).copyTo(File(root, e.path), overwrite = true) }
        plan.delete.forEach { File(root, it).delete() }
    }

    /**
     * Waits for the app to exit, moves the staged files in (replaced ones to .update\rollback),
     * re-checks every SHA-256, removes files the release dropped, starts the new version, and
     * rolls everything back if a step fails or the new version exits within 90 s without
     * writing .update\started-<N>.txt.
     */
    val HELPER_PS1 =
        """
        param([int]${'$'}AppPid, [string]${'$'}Root, [int]${'$'}Number, [string]${'$'}Exe)
        ${'$'}ErrorActionPreference = 'Stop'
        ${'$'}u = Join-Path ${'$'}Root '.update'
        ${'$'}stage = Join-Path ${'$'}u 'stage'
        ${'$'}back = Join-Path ${'$'}u 'rollback'
        ${'$'}log = Join-Path ${'$'}u 'helper.log'
        function Log([string]${'$'}m) { Add-Content -LiteralPath ${'$'}log -Value ((Get-Date).ToString('s') + ' ' + ${'$'}m) -Encoding UTF8 }
        function Result([string]${'$'}m) { Set-Content -LiteralPath (Join-Path ${'$'}u 'result.txt') -Value ${'$'}m -Encoding UTF8 }
        function MoveRetry([string]${'$'}from, [string]${'$'}to) {
          for (${'$'}k = 0; ${'$'}k -lt 30; ${'$'}k++) {
            try { Move-Item -LiteralPath ${'$'}from -Destination ${'$'}to -Force; return } catch { Start-Sleep -Milliseconds 300 }
          }
          Move-Item -LiteralPath ${'$'}from -Destination ${'$'}to -Force
        }
        function EnsureDir([string]${'$'}file) {
          ${'$'}d = [System.IO.Path]::GetDirectoryName(${'$'}file)
          if (-not (Test-Path -LiteralPath ${'$'}d)) { New-Item -ItemType Directory -Path ${'$'}d -Force | Out-Null }
        }
        ${'$'}done = New-Object System.Collections.ArrayList
        function Rollback {
          Log ('rolling back ' + ${'$'}done.Count + ' steps')
          for (${'$'}i = ${'$'}done.Count - 1; ${'$'}i -ge 0; ${'$'}i--) {
            ${'$'}d = ${'$'}done[${'$'}i]
            ${'$'}target = Join-Path ${'$'}Root ${'$'}d.Rel
            ${'$'}saved = Join-Path ${'$'}back ${'$'}d.Rel
            try {
              if (${'$'}d.Kind -eq 'R' -and (Test-Path -LiteralPath ${'$'}target)) { Remove-Item -LiteralPath ${'$'}target -Force }
              if (${'$'}d.HadOld) { MoveRetry ${'$'}saved ${'$'}target }
            } catch { Log ('rollback error ' + ${'$'}d.Rel + ': ' + ${'$'}_) }
          }
        }
        Log ('helper started for desktop-v' + ${'$'}Number)
        try {
          ${'$'}p = Get-Process -Id ${'$'}AppPid -ErrorAction SilentlyContinue
          if (${'$'}p -and -not ${'$'}p.WaitForExit(60000)) { Log 'app did not exit'; Result 'failed: SimpMusic Fix did not close'; exit 1 }
          Start-Sleep -Milliseconds 800
          if (Test-Path -LiteralPath ${'$'}back) { Remove-Item -LiteralPath ${'$'}back -Recurse -Force }
          New-Item -ItemType Directory -Path ${'$'}back -Force | Out-Null
          Remove-Item -LiteralPath (Join-Path ${'$'}u ('started-' + ${'$'}Number + '.txt')) -Force -ErrorAction SilentlyContinue
          ${'$'}lines = Get-Content -LiteralPath (Join-Path ${'$'}u 'plan.txt') -Encoding UTF8
          foreach (${'$'}line in ${'$'}lines) {
            if (-not ${'$'}line) { continue }
            ${'$'}f = ${'$'}line.Split([char]9)
            if (${'$'}f[0] -eq 'R') {
              ${'$'}rel = ${'$'}f[3].Replace('/', [System.IO.Path]::DirectorySeparatorChar)
              ${'$'}target = Join-Path ${'$'}Root ${'$'}rel
              ${'$'}src = Join-Path ${'$'}stage ${'$'}rel
              ${'$'}saved = Join-Path ${'$'}back ${'$'}rel
              ${'$'}had = Test-Path -LiteralPath ${'$'}target
              EnsureDir ${'$'}target
              if (${'$'}had) { EnsureDir ${'$'}saved; MoveRetry ${'$'}target ${'$'}saved }
              [void]${'$'}done.Add([pscustomobject]@{ Kind = 'R'; Rel = ${'$'}rel; HadOld = ${'$'}had })
              MoveRetry ${'$'}src ${'$'}target
              ${'$'}h = (Get-FileHash -LiteralPath ${'$'}target -Algorithm SHA256).Hash.ToLower()
              if (${'$'}h -ne ${'$'}f[1]) { throw ('hash mismatch after moving ' + ${'$'}rel) }
            } elseif (${'$'}f[0] -eq 'D') {
              ${'$'}rel = ${'$'}f[1].Replace('/', [System.IO.Path]::DirectorySeparatorChar)
              ${'$'}target = Join-Path ${'$'}Root ${'$'}rel
              if (Test-Path -LiteralPath ${'$'}target) {
                ${'$'}saved = Join-Path ${'$'}back ${'$'}rel
                EnsureDir ${'$'}saved
                MoveRetry ${'$'}target ${'$'}saved
                [void]${'$'}done.Add([pscustomobject]@{ Kind = 'D'; Rel = ${'$'}rel; HadOld = ${'$'}true })
              }
            }
          }
          Log ('swapped ' + ${'$'}done.Count + ' files')
        } catch {
          Log ('failed: ' + ${'$'}_)
          Rollback
          Result ('failed: ' + ${'$'}_ + ' (old version kept)')
          Start-Process -FilePath ${'$'}Exe -WorkingDirectory ${'$'}Root
          exit 1
        }
        Remove-Item -LiteralPath ${'$'}stage -Recurse -Force -ErrorAction SilentlyContinue
        Result ('ok desktop-v' + ${'$'}Number)
        ${'$'}new = Start-Process -FilePath ${'$'}Exe -WorkingDirectory ${'$'}Root -PassThru
        ${'$'}marker = Join-Path ${'$'}u ('started-' + ${'$'}Number + '.txt')
        for (${'$'}t = 0; ${'$'}t -lt 90; ${'$'}t++) {
          if (Test-Path -LiteralPath ${'$'}marker) { Log 'new version started'; exit 0 }
          if (${'$'}new.HasExited) { break }
          Start-Sleep -Seconds 1
        }
        if (Test-Path -LiteralPath ${'$'}marker) { Log 'new version started'; exit 0 }
        if (${'$'}new.HasExited) {
          Log 'new version exited without starting: rolling back'
          Rollback
          Result ('rolled back: desktop-v' + ${'$'}Number + ' did not start (old version kept)')
          Start-Process -FilePath ${'$'}Exe -WorkingDirectory ${'$'}Root
          exit 1
        }
        Log 'new version still starting after 90 s; kept'
        """.trimIndent()
}
