package com.omnicode.ai.runtime

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.*
import java.net.Socket
import java.util.concurrent.TimeUnit

data class CommandResult(
    val exitCode: Int,
    val output: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

class LinuxRuntimeManager(private val context: Context) {

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val baseDir = File(context.filesDir, "omnicode_env")
    private val tmpDir = File(context.cacheDir, "proot_tmp")
    private val rootfsDir = File(baseDir, "ubuntu-rootfs")
    val workspaceDir = File(context.filesDir, "workspace")

    // Android 16 SELinux/W^X Bypass: nativeLibraryDir থেকে libproot.so লোড করা হয়
    private val prootBinary = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    private var omniRouteProcess: Process? = null
    private var openCodeProcess: Process? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _terminalLogs = MutableStateFlow("OmniCode AI Runtime Engine (Android 16 Ready).\n")
    val terminalLogs: StateFlow<String> = _terminalLogs

    private val _installProgress = MutableStateFlow("")
    val installProgress: StateFlow<String> = _installProgress

    private val _isUbuntuReady = MutableStateFlow(false)
    val isUbuntuReady: StateFlow<Boolean> = _isUbuntuReady

    private val _isOmniRouteRunning = MutableStateFlow(false)
    val isOmniRouteRunning: StateFlow<Boolean> = _isOmniRouteRunning

    private val _isOpenCodeRunning = MutableStateFlow(false)
    val isOpenCodeRunning: StateFlow<Boolean> = _isOpenCodeRunning

    init {
        listOf(baseDir, tmpDir, rootfsDir, workspaceDir).forEach {
            if (!it.exists()) it.mkdirs()
        }
        _isUbuntuReady.value = File(rootfsDir, ".stack_verified").exists()
        appendLog("[Native PRoot] Path: ${prootBinary.absolutePath} (Exists: ${prootBinary.exists()}, Exec: ${prootBinary.canExecute()})")
    }

    suspend fun installFullLinuxStack(): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!prootBinary.exists()) {
                updateStatus("FATAL: libproot.so missing in nativeLibraryDir! Ensure arm64-v8a ABI.")
                return@withContext false
            }

            // ১. Ubuntu 24.04 ARM64 RootFS ডাউনলোড ও Extract
            val rootfsMarker = File(rootfsDir, ".rootfs_ok_v2")
            if (!rootfsMarker.exists()) {
                // আগের অসম্পূর্ণ/ভাঙা rootfs থাকলে পরিষ্কার করা
                if (rootfsDir.exists()) {
                    rootfsDir.deleteRecursively()
                    rootfsDir.mkdirs()
                }
                tmpDir.mkdirs()
                workspaceDir.mkdirs()

                updateStatus("Downloading Ubuntu 24.04 ARM64 RootFS...")
                val rootfsTar = File(tmpDir, "ubuntu-base.tar.gz")
                val ubuntuUrl = "https://cdimage.ubuntu.com/ubuntu-base/noble/daily/current/noble-base-arm64.tar.gz"
                downloadFile(ubuntuUrl, rootfsTar)

                updateStatus("Extracting Ubuntu RootFS...")
                extractTarGz(rootfsTar, rootfsDir)
                rootfsTar.delete()

                ensureRootfsPermissions()

                val resolvConf = File(rootfsDir, "etc/resolv.conf")
                resolvConf.parentFile?.mkdirs()
                resolvConf.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")

                // PRoot এর ভেতরে apt sandbox ইউজার সমস্যা এড়াতে কনফিগার করা
                val aptConf = File(rootfsDir, "etc/apt/apt.conf.d/99sandbox")
                aptConf.parentFile?.mkdirs()
                aptConf.writeText("APT::Sandbox::User \"root\";\n")

                rootfsMarker.writeText("ok")
                appendLog("[Ubuntu] RootFS extracted & configured.")
            }

            // ২. Exit-Code Verified Node.js, Git, OmniRoute & OpenCode Installation
            updateStatus("Installing Node.js 22, Git, OmniRoute & OpenCode (Verified Mode)...")
            val setupScript = """
                set -e
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -y
                apt-get install -y curl git ca-certificates python3
                if ! command -v node >/dev/null 2>&1; then
                    curl -fsSL https://deb.nodesource.com/setup_22.x | bash -
                    apt-get install -y nodejs
                fi
                npm install -g omniroute opencode-ai
                node -v
                npm -v
                echo "VERIFIED_OK"
            """.trimIndent()

            val result = executeInUbuntu(setupScript, forceRootfs = true)
            if (!result.isSuccess || !result.output.contains("VERIFIED_OK")) {
                updateStatus("Installation FAILED (Exit Code: ${result.exitCode}). Check Runtime Logs!")
                return@withContext false
            }

            syncOpenCodeConfig()
            File(rootfsDir, ".stack_verified").writeText("verified")
            _isUbuntuReady.value = true
            updateStatus("SUCCESS: Ubuntu + Node.js + OmniRoute + OpenCode Verified!")
            return@withContext true
        } catch (e: Exception) {
            updateStatus("Setup Exception: ${e.message}")
            appendLog("[Exception] ${e.stackTraceToString()}")
            return@withContext false
        }
    }

    private fun ensureRootfsPermissions() {
        val executableDirs = listOf("bin", "sbin", "usr/bin", "usr/sbin", "usr/local/bin", "lib", "usr/lib")
        executableDirs.forEach { rel ->
            val dir = File(rootfsDir, rel)
            if (dir.exists()) {
                dir.walkTopDown().forEach { f ->
                    if (f.isFile) {
                        f.setReadable(true, false)
                        if (rel.contains("bin") || f.name.endsWith(".so") || f.name.contains(".so.")) {
                            f.setExecutable(true, false)
                        }
                    }
                }
            }
        }
        // /bin/sh ও /usr/bin/bash বিদ্যমান না থাকলে fallback তৈরি
        val binSh = File(rootfsDir, "bin/sh")
        val usrBinBash = File(rootfsDir, "usr/bin/bash")
        val binBash = File(rootfsDir, "bin/bash")
        if (!binSh.exists() && binBash.exists()) {
            binBash.copyTo(binSh, overwrite = true)
            binSh.setExecutable(true, false)
        }
        if (!usrBinBash.exists() && binBash.exists()) {
            usrBinBash.parentFile?.mkdirs()
            binBash.copyTo(usrBinBash, overwrite = true)
            usrBinBash.setExecutable(true, false)
        }
    }

    fun syncOpenCodeConfig() {
        val prefs = context.getSharedPreferences("omnicode_keys", Context.MODE_PRIVATE)
        val useLocalOmniRoute = prefs.getBoolean("use_omniroute", true)
        val baseUrl = if (useLocalOmniRoute) {
            "http://127.0.0.1:20128/v1"
        } else {
            prefs.getString("custom_endpoint", "https://openrouter.ai/api/v1")!!
                .removeSuffix("/chat/completions")
        }
        val apiKey = prefs.getString("api_key", "omniroute-local-key").orEmpty().ifBlank { "omniroute-local-key" }
        val model = prefs.getString("model", "auto/best-coding").orEmpty().ifBlank { "auto/best-coding" }

        val configJson = JSONObject().apply {
            put("\$schema", "https://opencode.ai/config.json")
            put("model", "omniroute/$model")
            put("provider", JSONObject().apply {
                put("omniroute", JSONObject().apply {
                    put("npm", "@ai-sdk/openai-compatible")
                    put("name", "OmniRoute Gateway")
                    put("options", JSONObject().apply {
                        put("baseURL", baseUrl)
                        put("apiKey", apiKey)
                    })
                    put("models", JSONObject().apply {
                        put(model, JSONObject().put("name", model))
                    })
                })
            })
        }

        val openCodeConfigDir = File(rootfsDir, "root/.config/opencode")
        openCodeConfigDir.mkdirs()
        File(openCodeConfigDir, "opencode.json").writeText(configJson.toString(2))
        appendLog("[OpenCode Config] Synced -> Provider: $baseUrl | Model: $model")
    }

    suspend fun startOmniRoute() = withContext(Dispatchers.IO) {
        if (_isOmniRouteRunning.value) return@withContext
        appendLog("[OmniRoute] Starting AI Gateway on http://127.0.0.1:20128 ...")
        runtimeScope.launch {
            try {
                val cmd = buildProotCommand("npx omniroute --port 20128")
                val pb = ProcessBuilder(cmd)
                setupProotEnv(pb)
                pb.redirectErrorStream(true)
                omniRouteProcess = pb.start()
                streamOutput(omniRouteProcess!!, "[OmniRoute]")
            } catch (e: Exception) {
                appendLog("[OmniRoute Error] ${e.message}")
                _isOmniRouteRunning.value = false
            }
        }
        repeat(25) {
            delay(1000)
            if (isPortOpen("127.0.0.1", 20128)) {
                _isOmniRouteRunning.value = true
                appendLog("[OmniRoute] LIVE at http://127.0.0.1:20128")
                return@withContext
            }
        }
        appendLog("[OmniRoute] Warning: Port 20128 did not respond within 25s.")
    }

    fun stopOmniRoute() {
        omniRouteProcess?.destroyForcibly()
        omniRouteProcess = null
        _isOmniRouteRunning.value = false
        appendLog("[OmniRoute] Stopped.")
    }

    suspend fun startOpenCodeServer() = withContext(Dispatchers.IO) {
        if (_isOpenCodeRunning.value) return@withContext
        syncOpenCodeConfig()
        appendLog("[OpenCode] Starting OpenCode Server on :4096...")
        runtimeScope.launch {
            try {
                val cmd = buildProotCommand("cd /workspace && npx opencode serve --port 4096")
                val pb = ProcessBuilder(cmd)
                setupProotEnv(pb)
                pb.redirectErrorStream(true)
                openCodeProcess = pb.start()
                _isOpenCodeRunning.value = true
                streamOutput(openCodeProcess!!, "[OpenCode]")
            } catch (e: Exception) {
                appendLog("[OpenCode Error] ${e.message}")
                _isOpenCodeRunning.value = false
            }
        }
    }

    fun stopOpenCodeServer() {
        openCodeProcess?.destroyForcibly()
        openCodeProcess = null
        _isOpenCodeRunning.value = false
        appendLog("[OpenCode] Stopped.")
    }

    suspend fun executeInUbuntu(
        command: String,
        forceRootfs: Boolean = false,
        extraEnv: Map<String, String> = emptyMap()
    ): CommandResult = withContext(Dispatchers.IO) {
        appendLog("root@omnicode:/workspace# $command")
        return@withContext try {
            if (!prootBinary.exists() || (!forceRootfs && !_isUbuntuReady.value)) {
                return@withContext CommandResult(-1, "Ubuntu Runtime is not installed yet. Please install it first.")
            }

            val cmd = buildProotCommand("cd /workspace && $command")
            val pb = ProcessBuilder(cmd)
            setupProotEnv(pb, extraEnv)
            pb.redirectErrorStream(true)

            val process = pb.start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.append(line).append("\n")
                    appendLog(line ?: "")
                }
            }
            val code = process.waitFor()
            CommandResult(code, output.toString())
        } catch (e: Exception) {
            val err = "Exec Exception: ${e.message}"
            appendLog(err)
            CommandResult(-1, err)
        }
    }

    private fun buildProotCommand(shellCommand: String): List<String> {
        val shellPath = if (File(rootfsDir, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
        return listOf(
            prootBinary.absolutePath,
            "--kill-on-exit",
            "--link2symlink",
            "-r", rootfsDir.absolutePath,
            "-0",
            "-w", "/root",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${workspaceDir.absolutePath}:/workspace",
            shellPath, "-c", shellCommand
        )
    }

    private fun setupProotEnv(pb: ProcessBuilder, extraEnv: Map<String, String> = emptyMap()) {
        val env = pb.environment()
        env["PROOT_TMP_DIR"] = tmpDir.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        env["PROOT_NO_TMP_DIR"] = "1"
        env["HOME"] = "/root"
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["TERM"] = "xterm-256color"
        env.putAll(extraEnv)
    }

    private fun downloadFile(url: String, dest: File) {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} downloading $url")
            response.body?.byteStream()?.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
        }
    }

    private fun extractTarGz(tarGzFile: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        val symlinks = mutableListOf<Pair<String, String>>()

        FileInputStream(tarGzFile).use { fis ->
            BufferedInputStream(fis).use { bis ->
                GzipCompressorInputStream(bis).use { gzis ->
                    TarArchiveInputStream(gzis).use { tais ->
                        var entry = tais.nextEntry
                        while (entry != null) {
                            val cleanName = entry.name.removePrefix("./")
                            if (cleanName.isNotEmpty()) {
                                val outFile = File(destDir, cleanName)
                                if (!outFile.canonicalPath.startsWith(canonicalDest) && outFile.canonicalPath != destDir.canonicalPath) {
                                    throw SecurityException("Blocked Zip-Slip entry: ${entry.name}")
                                }
                                if (entry.isDirectory) {
                                    outFile.mkdirs()
                                } else if (entry.isSymbolicLink) {
                                    symlinks.add(cleanName to entry.linkName)
                                } else {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos -> tais.copyTo(fos) }
                                    outFile.setReadable(true, false)
                                    if ((entry.mode and 0b001001001) != 0) {
                                        outFile.setExecutable(true, false)
                                    }
                                }
                            }
                            entry = tais.nextEntry
                        }
                    }
                }
            }
        }

        // Symlink গুলো সেট করা; সিমলিংক কাজ না করলে আসল ফাইল কপি করে বসানো
        for ((linkRel, target) in symlinks) {
            val linkFile = File(destDir, linkRel)
            linkFile.parentFile?.mkdirs()
            if (linkFile.exists()) linkFile.delete()
            var created = false
            try {
                val p = Runtime.getRuntime().exec(arrayOf("ln", "-sf", target, linkFile.absolutePath))
                if (p.waitFor() == 0 && linkFile.exists()) {
                    created = true
                }
            } catch (_: Exception) {}

            if (!created) {
                val resolvedTarget = if (target.startsWith("/")) {
                    File(destDir, target.removePrefix("/"))
                } else {
                    File(linkFile.parentFile, target)
                }
                if (resolvedTarget.exists() && resolvedTarget.isFile) {
                    try {
                        resolvedTarget.copyTo(linkFile, overwrite = true)
                        linkFile.setReadable(true, false)
                        linkFile.setExecutable(resolvedTarget.canExecute(), false)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun streamOutput(process: Process, prefix: String) {
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                appendLog("$prefix $line")
            }
        }
    }

    private fun isPortOpen(host: String, port: Int): Boolean {
        return try {
            Socket(host, port).use { true }
        } catch (_: Exception) {
            false
        }
    }

    private fun updateStatus(msg: String) {
        _installProgress.value = msg
        appendLog("[Status] $msg")
    }

    private fun appendLog(msg: String) {
        _terminalLogs.value = (_terminalLogs.value + "\n" + msg).takeLast(15000)
    }
}
