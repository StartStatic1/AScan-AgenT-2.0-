package com.ascan.ascanagent.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

object UpdateChecker {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * Metadados de atualizacao vindos do servidor licenciado
     * (GET /api/app/resources/update com o token). Nao existe mais
     * arquivo publico de versao nem URL de APK fora do servidor.
     */
    fun fetch(context: Context): RemoteVersion? =
        LicenseManager.fetchUpdate(context)

    /**
     * true se esta versao esta abaixo da minima obrigatoria do servidor
     * (por versionCode, preferido, ou pelo nome da versao minima).
     * Abaixo da minima o app nao abre: so a tela de atualizacao.
     */
    fun isBelowMin(remote: RemoteVersion): Boolean {
        if (remote.minVersionCode > 0) {
            return AppConfig.VERSION_CODE < remote.minVersionCode
        }
        return remote.minVersion.isNotBlank() && isNewer(remote.minVersion)
    }

    fun isNewer(remote: String, local: String = AppConfig.VERSION): Boolean {
        fun parts(v: String): List<Int> =
            v.replace("-native", "", ignoreCase = true)
                .split(Regex("[^0-9]+"))
                .filter { it.isNotEmpty() }
                .map { it.toIntOrNull() ?: 0 }

        val a = parts(remote)
        val b = parts(local)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x > y) return true
            if (x < y) return false
        }
        return false
    }

    /**
     * Baixa o APK (metadados sempre do servidor licenciado; o arquivo
     * pode estar nele, com token, ou em https externo sem token e com
     * SHA-256 obrigatorio), verifica o hash e abre o instalador.
     * @return null se ok, ou mensagem de erro
     */
    fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        expectedSha256: String = "",
        onProgress: ((Int) -> Unit)? = null
    ): String? {
        if (apkUrl.isBlank()) return "URL do APK vazia"
        // No servidor licenciado: vai com token. Fora dele: so https,
        // SEM token (nunca vaza) e so com SHA-256 conferido abaixo.
        val licensedUrl = LicenseManager.resolveLicensedUrl(apkUrl)
        val downloadUrl = licensedUrl
            ?: apkUrl.takeIf { it.startsWith("https://", true) }
            ?: return "URL de atualizacao nao aceita"
        if (licensedUrl == null && expectedSha256.isBlank()) {
            return "Atualizacao externa sem SHA-256 — recusada"
        }
        return try {
            val builder = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "AScanAgent/${AppConfig.VERSION}")
            if (licensedUrl != null) {
                builder.header("Authorization", "Bearer ${LicenseManager.token(context)}")
                builder.header("X-Device-Id", LicenseManager.deviceId(context))
            }
            val req = builder.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "HTTP ${resp.code}"
                val body = resp.body ?: return "Resposta vazia"
                val total = body.contentLength()
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(dir, "AScan-Agent-update.apk")
                if (outFile.exists()) outFile.delete()

                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(32 * 1024)
                        var read: Int
                        var done = 0L
                        while (input.read(buf).also { read = it } != -1) {
                            done += read
                            if (done > 200L * 1024 * 1024) {
                                outFile.delete()
                                return "APK grande demais — download recusado"
                            }
                            output.write(buf, 0, read)
                            if (total > 0 && onProgress != null) {
                                onProgress(((done * 100) / total).toInt().coerceIn(0, 100))
                            }
                        }
                        output.flush()
                    }
                }

                if (outFile.length() < 50_000) {
                    outFile.delete()
                    return "APK invalido (muito pequeno)"
                }

                // Verifica o SHA-256 antes de instalar (antes so checava o
                // tamanho — um APK adulterado passava).
                if (expectedSha256.isNotBlank()) {
                    val actual = sha256Hex(outFile)
                    if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                        outFile.delete()
                        return "SHA-256 nao confere — download rejeitado"
                    }
                }

                installApk(context, outFile)
                null
            }
        } catch (e: Exception) {
            e.message ?: "Falha no download"
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun installApk(context: Context, file: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
        context.startActivity(intent)
    }
}
