package com.ascan.ascanagent.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Blindagem AScan — licença conferida no servidor do Botan.
 *
 * Regras:
 * - O app NÃO conhece nenhum repositório de origem. Combos, proxies e
 *   atualização só vêm do servidor licenciado ([AppConfig.SERVER_BASE]),
 *   com `Authorization: Bearer <token>` emitido na ativação.
 * - O token nunca é enviado para host diferente do servidor licenciado
 *   (ver [resolveLicensedUrl]): se o servidor devolver uma URL externa,
 *   o download é recusado em vez de vazar o token.
 * - TLS normal do sistema aqui (nada de trust-all): o cliente permissivo
 *   do scanner continua existindo só para os servidores escaneados.
 * - Sem internet: carência de [OFFLINE_GRACE_MS] a partir da última
 *   validação boa (e nunca além do vencimento). Depois disso, trava.
 * - Revogação/vencimento (HTTP 401/403 ou `ok:false` com motivo) apaga o
 *   token local e devolve o app para a tela de ativação.
 *
 * Contrato com o servidor (server/src/app.js, alinhado 2026-12-14):
 *   POST /api/app/activate    {code, deviceId, deviceName, appVersion}
 *                             -> {ok, sessionToken,
 *                                 license:{annotation, expiresAt,...},
 *                                 minVersion}
 *   POST /api/app/revalidate  (Bearer) {deviceId, deviceName, appVersion}
 *                             -> {ok, status, expiresAt, daysLeft,
 *                                 minVersion, latestVersion}
 *   POST /api/app/heartbeat   (Bearer) idem + telemetria {scanning,
 *                             targetHost (so o host), tested, hits,
 *                             scanSeconds} + contadores extras
 *   GET  /api/app/resources/combos   (Bearer) texto do(s) combo(s)
 *   GET  /api/app/resources/proxies  (Bearer) texto, 1 proxy por linha
 *   GET  /api/app/resources/update   (Bearer) {version, apk_url,
 *                             sha256, message}
 *   Erros: 401 codigo/sessao invalida, 403 revogado/vencido,
 *          409 aparelho diferente/limite, 426 abaixo da versao minima,
 *          429 muitas tentativas.
 */
object LicenseManager {

    /** Carência offline após a última validação boa: 48h. */
    const val OFFLINE_GRACE_MS = 48L * 60 * 60 * 1000

    private const val PREFS = "ascan_license"

    // Cliente próprio, TLS padrão (validado). NÃO reusar o do XtreamApi.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val JSON = "application/json; charset=utf-8".toMediaType()

    enum class Status {
        /** Licença válida (online ou dentro da carência offline). */
        ACTIVE,

        /** Sem token, código inválido, revogado ou vencido: pedir código. */
        NEED_ACTIVATION,

        /** Versão abaixo da mínima: bloquear até atualizar. */
        UPDATE_REQUIRED,

        /** Assinatura do APK diferente da esperada (mod reassinado). */
        BAD_SIGNATURE,

        /** Sem rede e fora da carência: pedir conexão p/ revalidar. */
        OFFLINE_EXPIRED
    }

    data class LicenseInfo(
        val plan: String = "",
        val holderName: String = "",
        val expiresAtMs: Long = 0L,
        val offlineGrace: Boolean = false
    ) {
        val daysLeft: Long
            get() = if (expiresAtMs <= 0L) -1
            else ((expiresAtMs - System.currentTimeMillis()) / 86_400_000L)
                .coerceAtLeast(0)
    }

    data class LicenseResult(
        val status: Status,
        val message: String = "",
        val info: LicenseInfo? = null,
        val update: RemoteVersion? = null
    ) {
        val active: Boolean get() = status == Status.ACTIVE
    }

    /** Contadores de telemetria enviados no heartbeat. */
    data class Counters(
        val targetHost: String = "",
        val scanSeconds: Long = 0,
        val checks: Int = 0,
        val hits: Int = 0,
        val unlimited: Int = 0,
        val errors403: Int = 0,
        val errors429: Int = 0,
        val timeouts: Int = 0,
        val cpm: Int = 0,
        val servers: Int = 0,
        val comboLines: Int = 0,
        val proxies: Int = 0,
        val threads: Int = 0
    )

    // ------------------------------------------------------------------
    // Identidade do aparelho / assinatura
    // ------------------------------------------------------------------

    /**
     * Id estável do aparelho, como hash (o ANDROID_ID cru não sai do
     * aparelho). Se o ANDROID_ID vier vazio, gera um UUID e guarda.
     */
    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.takeIf { it.isNotBlank() }?.let { return it }
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        }
        val raw = if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c") {
            "ascan:$androidId:${context.packageName}"
        } else {
            "ascan-uuid:${UUID.randomUUID()}"
        }
        val id = sha256Hex(raw.toByteArray(Charsets.UTF_8))
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    fun deviceName(): String =
        listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .trim()
            .ifBlank { "Android" }

    /** SHA-256 (hex, minúsculo) do certificado que assinou este APK. */
    fun signingCertSha256(context: Context): String {
        return try {
            val pm = context.packageManager
            val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signing = info.signingInfo ?: return ""
                val signers = if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else {
                    signing.signingCertificateHistory
                }
                signers?.map { it.toByteArray() }.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                info.signatures?.map { it.toByteArray() }.orEmpty()
            }
            // Com vários signers, o hash é do conjunto ordenado.
            val joined = certs.sortedBy { sha256Hex(it) }
                .joinToString(":") { sha256Hex(it) }
            if (joined.isBlank()) "" else sha256Hex(joined.toByteArray(Charsets.UTF_8))
                .let { if (certs.size == 1) sha256Hex(certs[0]) else it }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * true  = assinatura confere (ou placeholder ainda não preenchido —
     *         nesse caso o hash vai ao servidor, que pode barrar lá);
     * false = placeholder preenchido e assinatura diferente (mod).
     */
    fun signatureOk(context: Context): Boolean {
        val expected = AppConfig.EXPECTED_SIGNING_SHA256.trim().lowercase()
        if (expected.isBlank()) return true
        val actual = signingCertSha256(context).lowercase()
        return actual.isNotBlank() && actual == expected
    }

    // ------------------------------------------------------------------
    // Token local
    // ------------------------------------------------------------------

    fun token(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("token", "") ?: ""

    fun hasToken(context: Context): Boolean = token(context).isNotBlank()

    fun clear(context: Context) {
        // Mantém device_id (o aparelho continua sendo o mesmo aparelho).
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("token")
            .remove("expires_at")
            .remove("plan")
            .remove("holder_name")
            .remove("last_validated_at")
            .apply()
    }

    private fun saveSession(context: Context, token: String, info: LicenseInfo) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("token", token)
            .putLong("expires_at", info.expiresAtMs)
            .putString("plan", info.plan)
            .putString("holder_name", info.holderName)
            .putLong("last_validated_at", System.currentTimeMillis())
            .apply()
    }

    private fun savedInfo(context: Context, offlineGrace: Boolean): LicenseInfo {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LicenseInfo(
            plan = prefs.getString("plan", "") ?: "",
            holderName = prefs.getString("holder_name", "") ?: "",
            expiresAtMs = prefs.getLong("expires_at", 0L),
            offlineGrace = offlineGrace
        )
    }

    // ------------------------------------------------------------------
    // Ativação / revalidação
    // ------------------------------------------------------------------

    /** Ativa com o código digitado. Chamado só da tela de ativação. */
    fun activate(context: Context, code: String): LicenseResult {
        val clean = code.trim()
        if (clean.isEmpty()) {
            return LicenseResult(Status.NEED_ACTIVATION, "Digite o código de ativação.")
        }
        if (!signatureOk(context)) {
            return LicenseResult(
                Status.BAD_SIGNATURE,
                "Este APK não é o original (assinatura diferente). " +
                    "Baixe a versão oficial e tente de novo."
            )
        }
        val payload = basePayload(context).put("code", clean)
        return postLicense(context, "/api/app/activate", payload, useToken = false)
    }

    /**
     * Revalida a licença guardada. Chamar ao abrir o app e
     * periodicamente enquanto ele estiver aberto.
     */
    fun validate(context: Context): LicenseResult {
        if (!signatureOk(context)) {
            return LicenseResult(
                Status.BAD_SIGNATURE,
                "Este APK não é o original (assinatura diferente)."
            )
        }
        if (!hasToken(context)) {
            return LicenseResult(Status.NEED_ACTIVATION, "Ative com seu código.")
        }
        return postLicense(context, "/api/app/revalidate", basePayload(context), useToken = true)
    }

    private fun basePayload(context: Context): JSONObject = JSONObject()
        // Nomes do contrato do servidor (camelCase) + extras que o
        // servidor pode passar a usar (assinatura p/ anti-mod).
        .put("deviceId", deviceId(context))
        .put("deviceName", deviceName())
        .put("appVersion", AppConfig.VERSION)
        .put("versionCode", AppConfig.VERSION_CODE)
        .put("signatureSha256", signingCertSha256(context))

    private fun postLicense(
        context: Context,
        path: String,
        payload: JSONObject,
        useToken: Boolean
    ): LicenseResult {
        val url = resolveLicensedUrl(path)
            ?: return LicenseResult(Status.NEED_ACTIVATION, "Servidor não configurado.")
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "AScanAgent/${AppConfig.VERSION}")
            .post(payload.toString().toRequestBody(JSON))
        if (useToken) {
            builder.header("Authorization", "Bearer ${token(context)}")
            builder.header("X-Device-Id", deviceId(context))
        }
        return try {
            client.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                when {
                    resp.code == 401 || resp.code == 403 -> {
                        // Revogado / vencido / aparelho trocado: apaga tudo.
                        clear(context)
                        LicenseResult(
                            Status.NEED_ACTIVATION,
                            serverMessage(json)
                                ?: "Licença inválida, vencida ou revogada. " +
                                "Confira o código ou fale com o suporte."
                        )
                    }
                    resp.code == 426 -> LicenseResult(
                        Status.UPDATE_REQUIRED,
                        serverMessage(json) ?: "Atualização obrigatória.",
                        update = parseUpdate(json)
                    )
                    !resp.isSuccessful -> LicenseResult(
                        Status.NEED_ACTIVATION,
                        serverMessage(json) ?: "Servidor respondeu ${resp.code}. Tente de novo."
                    )
                    json == null -> LicenseResult(
                        Status.NEED_ACTIVATION,
                        "Resposta inválida do servidor. Tente de novo."
                    )
                    json.optBoolean("ok", true) == false -> {
                        // ok:false em 200 também é recusa (ex.: código usado
                        // em outro aparelho). Não mantém token velho.
                        if (useToken) clear(context)
                        val update = parseUpdate(json)
                        if (update != null && UpdateChecker.isBelowMin(update)) {
                            LicenseResult(
                                Status.UPDATE_REQUIRED,
                                serverMessage(json) ?: "Atualização obrigatória.",
                                update = update
                            )
                        } else {
                            LicenseResult(
                                Status.NEED_ACTIVATION,
                                serverMessage(json) ?: "Código não aceito."
                            )
                        }
                    }
                    else -> {
                        val newToken = firstString(
                            json, "sessionToken", "token", "license_token", "session_token", "access_token"
                        ).ifBlank { if (useToken) token(context) else "" }
                        if (newToken.isBlank()) {
                            return LicenseResult(
                                Status.NEED_ACTIVATION,
                                "Servidor não emitiu a licença. Tente de novo."
                            )
                        }
                        val lic = json.optJSONObject("license")
                        val info = LicenseInfo(
                            plan = firstString(json, "plan", "plano").ifBlank {
                                lic?.let {
                                    val days = it.optInt("validityDays", 0)
                                    if (days > 0) "$days dias" else "Vitalicio"
                                } ?: ""
                            },
                            holderName = firstString(
                                json, "annotation", "name", "holder", "holder_name"
                            ).ifBlank { lic?.optString("annotation", "") ?: "" },
                            expiresAtMs = parseExpiry(json).takeIf { it > 0 }
                                ?: lic?.let { parseExpiry(it) } ?: 0L
                        )
                        if (info.expiresAtMs in 1 until System.currentTimeMillis()) {
                            clear(context)
                            return LicenseResult(
                                Status.NEED_ACTIVATION,
                                "Licença vencida. Renove para continuar."
                            )
                        }
                        saveSession(context, newToken, info)
                        val update = parseUpdate(json)
                        if (update != null && UpdateChecker.isBelowMin(update)) {
                            LicenseResult(
                                Status.UPDATE_REQUIRED,
                                update.message.ifBlank { "Atualização obrigatória." },
                                info = info,
                                update = update
                            )
                        } else {
                            LicenseResult(Status.ACTIVE, "", info = info, update = update)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Sem rede: só a revalidação tem carência; ativação nova não.
            if (useToken) offlineFallback(context)
            else LicenseResult(
                Status.NEED_ACTIVATION,
                "Sem conexão com o servidor de ativação. Confira a internet e tente de novo."
            )
        }
    }

    private fun offlineFallback(context: Context): LicenseResult {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastOk = prefs.getLong("last_validated_at", 0L)
        val expires = prefs.getLong("expires_at", 0L)
        val now = System.currentTimeMillis()
        val withinGrace = lastOk > 0 && now - lastOk <= OFFLINE_GRACE_MS
        val notExpired = expires <= 0L || now < expires
        return if (withinGrace && notExpired) {
            LicenseResult(Status.ACTIVE, "", info = savedInfo(context, offlineGrace = true))
        } else {
            LicenseResult(
                Status.OFFLINE_EXPIRED,
                "Não foi possível revalidar sua licença. Conecte à internet para continuar."
            )
        }
    }

    // ------------------------------------------------------------------
    // Heartbeat / telemetria
    // ------------------------------------------------------------------

    /**
     * Pulso periódico: diz ao servidor se está escaneando e os contadores
     * da sessão. O servidor registra IP, horário e versão a partir da
     * conexão. A resposta pode revogar (401/403/`ok:false`), mandar
     * atualizar (versão mínima) ou só confirmar.
     *
     * @return resultado a aplicar na UI, ou null se foi só telemetria e
     *         a rede falhou (heartbeat perdido não trava quem pagou —
     *         quem trava é a revalidação fora da carência).
     */
    fun heartbeat(
        context: Context,
        scanning: Boolean,
        paused: Boolean,
        counters: Counters
    ): LicenseResult? {
        if (!hasToken(context)) return null
        val url = resolveLicensedUrl("/api/app/heartbeat") ?: return null
        val payload = basePayload(context)
            // Telemetria do contrato: so o HOST alvo (nunca credencial
            // nem URL completa — o servidor tambem sanitiza).
            .put("scanning", scanning)
            .put("paused", paused)
            .put("targetHost", counters.targetHost)
            .put("tested", counters.checks)
            .put("hits", counters.hits)
            .put("scanSeconds", counters.scanSeconds)
            .put(
                "counters", JSONObject()
                    .put("checks", counters.checks)
                    .put("hits", counters.hits)
                    .put("unlimited", counters.unlimited)
                    .put("errors_403", counters.errors403)
                    .put("errors_429", counters.errors429)
                    .put("timeouts", counters.timeouts)
                    .put("cpm", counters.cpm)
                    .put("servers", counters.servers)
                    .put("combo_lines", counters.comboLines)
                    .put("proxies", counters.proxies)
                    .put("threads", counters.threads)
            )
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "AScanAgent/${AppConfig.VERSION}")
            .header("Authorization", "Bearer ${token(context)}")
            .header("X-Device-Id", deviceId(context))
            .post(payload.toString().toRequestBody(JSON))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                when {
                    resp.code == 401 || resp.code == 403 -> {
                        clear(context)
                        LicenseResult(
                            Status.NEED_ACTIVATION,
                            serverMessage(json)
                                ?: "Licença revogada ou vencida. Ative novamente."
                        )
                    }
                    resp.code == 426 -> LicenseResult(
                        Status.UPDATE_REQUIRED,
                        serverMessage(json) ?: "Atualização obrigatória.",
                        update = parseUpdate(json)
                    )
                    resp.isSuccessful && json?.optBoolean("ok", true) == false -> {
                        clear(context)
                        LicenseResult(
                            Status.NEED_ACTIVATION,
                            serverMessage(json) ?: "Licença revogada ou vencida."
                        )
                    }
                    resp.isSuccessful -> {
                        // Heartbeat bom também conta como revalidação leve:
                        // renova a carência e o vencimento conhecido.
                        val expires = json?.let { parseExpiry(it) } ?: 0L
                        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        val edit = prefs.edit()
                            .putLong("last_validated_at", System.currentTimeMillis())
                        if (expires > 0) edit.putLong("expires_at", expires)
                        edit.apply()
                        val update = parseUpdate(json)
                        if (update != null && UpdateChecker.isBelowMin(update)) {
                            LicenseResult(
                                Status.UPDATE_REQUIRED,
                                update.message.ifBlank { "Atualização obrigatória." },
                                info = savedInfo(context, offlineGrace = false),
                                update = update
                            )
                        } else {
                            LicenseResult(
                                Status.ACTIVE, "",
                                info = savedInfo(context, offlineGrace = false),
                                update = update
                            )
                        }
                    }
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Recursos licenciados: combos / proxies / update
    // ------------------------------------------------------------------

    /**
     * GET autenticado no servidor licenciado. Recusa URL de outro host
     * para o token nunca vazar. @return corpo ou null.
     */
    fun getLicensedText(context: Context, pathOrUrl: String, timeoutSec: Long = 30): String? {
        if (!hasToken(context)) return null
        val url = resolveLicensedUrl(pathOrUrl) ?: return null
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "AScanAgent/${AppConfig.VERSION}")
            .header("Authorization", "Bearer ${token(context)}")
            .header("X-Device-Id", deviceId(context))
        // X-App-Version alimenta a versao minima no servidor. No recurso
        // de UPDATE ele e omitido de proposito: quem esta abaixo da
        // minima precisa conseguir baixar o APK novo (senao trava sem
        // saida). O servidor deve isentar resources/update do 426.
        if (!url.contains("/resources/update")) {
            builder.header("X-App-Version", AppConfig.VERSION)
        }
        val req = builder.get().build()
        return try {
            client.newBuilder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
                .newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        clear(context)
                        null
                    } else if (resp.isSuccessful) {
                        resp.body?.string()
                    } else null
                }
        } catch (_: Exception) {
            null
        }
    }

    // Cache das secoes do combos.txt ja baixado (nome -> texto).
    @Volatile
    private var comboCache: Map<String, String> = emptyMap()

    fun cachedComboText(name: String): String? = comboCache[name]

    /**
     * Combos do servidor licenciado: GET /api/app/resources/combos
     * devolve UM texto. Se o texto tiver secoes marcadas com
     * "# === Nome do combo ===", cada secao vira um combo escolhivel
     * (como era antes, varios combos); sem marcacao, e um combo so.
     * @return (nome, url licenciada) — o texto fica em cache.
     */
    fun listCombos(context: Context): List<Pair<String, String>> {
        // Lista leve primeiro: so nomes/tamanhos (o arquivo inteiro tem
        // dezenas de MB; baixar tudo so pra listar travava a tela).
        // O texto de cada combo so baixa quando ele e escolhido.
        getLicensedText(context, "/api/app/resources/combos/list", timeoutSec = 20)?.let { listBody ->
            val arr = runCatching {
                JSONObject(listBody).optJSONArray("combos") ?: JSONArray()
            }.getOrDefault(JSONArray())
            val out = mutableListOf<Pair<String, String>>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                if (name.isBlank()) continue
                val encoded = java.net.URLEncoder.encode(name, "UTF-8")
                val url = resolveLicensedUrl("/api/app/resources/combos?name=$encoded")
                if (url != null) out += name to url
            }
            if (out.isNotEmpty()) return out
        }
        // Servidor antigo sem /list: caminho anterior (arquivo inteiro).
        val body = getLicensedText(context, "/api/app/resources/combos", timeoutSec = 60)
            ?: return emptyList()
        val trimmed = body.trim()
        // Compatibilidade: se um dia o servidor devolver JSON de lista.
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val arr: JSONArray = runCatching {
                if (trimmed.startsWith("[")) JSONArray(trimmed)
                else JSONObject(trimmed).optJSONArray("combos") ?: JSONArray()
            }.getOrDefault(JSONArray())
            val out = mutableListOf<Pair<String, String>>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = firstString(item, "name", "nome", "file", "filename")
                val rawUrl = firstString(item, "url", "download_url", "path", "href")
                val url = resolveLicensedUrl(rawUrl)
                if (name.isNotBlank() && url != null) out += name to url
            }
            if (out.isNotEmpty()) return out.sortedBy { it.first.lowercase() }
        }
        val sections = LinkedHashMap<String, StringBuilder>()
        var current = "Combos online"
        sections[current] = StringBuilder()
        val header = Regex("^#\\s*=+\\s*(.+?)\\s*=+\\s*$")
        for (line in body.lineSequence()) {
            val m = header.matchEntire(line.trim())
            if (m != null) {
                current = m.groupValues[1].trim()
                if (!sections.containsKey(current)) sections[current] = StringBuilder()
            } else {
                sections.getValue(current).appendLine(line)
            }
        }
        val usable = sections.entries
            .map { it.key to it.value.toString() }
            .filter { (_, text) -> text.lineSequence().any { l ->
                val t = l.trim(); t.isNotEmpty() && !t.startsWith("#")
            } }
        comboCache = usable.toMap()
        val url = resolveLicensedUrl("/api/app/resources/combos") ?: return emptyList()
        return usable.map { it.first to url }
    }

    /**
     * Proxies do servidor licenciado (linhas cruas; o teste de quais
     * estão vivos continua no aparelho, como antes).
     * Aceita JSON {proxies:[...]}, {files:[{name,url}]} ou texto puro.
     */
    fun fetchProxies(context: Context): List<String> {
        val body = getLicensedText(context, "/api/app/resources/proxies", timeoutSec = 30)
            ?: return emptyList()
        val trimmed = body.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return trimmed.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() }.toList()
        }
        return runCatching {
            val out = mutableListOf<String>()
            val root: Any = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
            fun addArray(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    when (val v = arr.opt(i)) {
                        is String -> out += v
                        is JSONObject -> {
                            val direct = firstString(v, "proxy", "url", "address", "host")
                            val fileUrl = firstString(v, "download_url", "path", "href")
                            when {
                                fileUrl.isNotBlank() -> {
                                    getLicensedText(context, fileUrl)?.let { text ->
                                        out += text.lineSequence().map { it.trim() }
                                            .filter { it.isNotEmpty() }
                                    }
                                }
                                direct.isNotBlank() -> out += direct
                            }
                        }
                    }
                }
            }
            when (root) {
                is JSONArray -> addArray(root)
                is JSONObject -> {
                    addArray(root.optJSONArray("proxies"))
                    addArray(root.optJSONArray("items"))
                    addArray(root.optJSONArray("files"))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    /** Metadados de atualização via servidor licenciado. */
    fun fetchUpdate(context: Context): RemoteVersion? {
        val body = getLicensedText(context, "/api/app/resources/update", timeoutSec = 20) ?: return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return parseUpdate(json, rootIsUpdate = true)
    }

    // ------------------------------------------------------------------
    // Parsing / utilidades
    // ------------------------------------------------------------------

    /**
     * Resolve caminho relativo contra [AppConfig.SERVER_BASE] e só aceita
     * URL absoluta do MESMO host (https). Qualquer outra coisa = null.
     */
    fun resolveLicensedUrl(pathOrUrl: String): String? {
        val base = AppConfig.SERVER_BASE.trim().trimEnd('/')
        if (base.isBlank()) return null
        val value = pathOrUrl.trim()
        if (value.isEmpty()) return null
        if (!value.startsWith("http://", true) && !value.startsWith("https://", true)) {
            return base + if (value.startsWith("/")) value else "/$value"
        }
        // Absoluta: mesmo esquema+host da base, senão recusa (anti-vazamento
        // de token e anti-redirect para origem não licenciada).
        val baseHost = base.substringAfter("://").substringBefore("/")
        val valueHost = value.substringAfter("://").substringBefore("/")
        val sameScheme = value.startsWith(base.substringBefore("://") + "://", true)
        return if (sameScheme && valueHost.equals(baseHost, ignoreCase = true)) value else null
    }

    /**
     * Extrai o bloco de update de uma resposta qualquer do servidor.
     * Aceita `update:{...}` aninhado ou os campos na raiz
     * (`min_version_code` sozinho já basta para forçar).
     */
    fun parseUpdate(json: JSONObject?, rootIsUpdate: Boolean = false): RemoteVersion? {
        if (json == null) return null
        val u = json.optJSONObject("update") ?: if (rootIsUpdate) json else null
        val minCode = when {
            u != null && u.has("min_version_code") -> u.optInt("min_version_code", 0)
            json.has("min_version_code") -> json.optInt("min_version_code", 0)
            else -> 0
        }
        val minVersionName = firstString(json, "minVersion", "min_version")
        val latestName = firstString(json, "latestVersion", "latest_version")
        if (u == null && minCode <= 0 && minVersionName.isBlank() &&
            latestName.isBlank() && !rootIsUpdate
        ) return null
        val src = u ?: json
        val apkRaw = firstString(src, "apk_url", "apkUrl", "download_url", "url")
        return RemoteVersion(
            version = firstString(src, "version", "latest_version", "latest")
                .ifBlank { latestName },
            minVersion = firstString(src, "min_version", "minVersion")
                .ifBlank { minVersionName },
            force = src.optBoolean("force", false) ||
                src.optBoolean("force_update", false) ||
                src.optBoolean("forceUpdate", false) ||
                (minCode > 0 && AppConfig.VERSION_CODE < minCode),
            // APK pode estar hospedado fora (https + sha256 obrigatorio
            // no download, sem token). URL relativa = servidor licenciado.
            apkUrl = apkRaw.let {
                resolveLicensedUrl(it)
                    ?: it.takeIf { v -> v.startsWith("https://", true) } ?: ""
            },
            message = firstString(src, "message", "mensagem", "notes"),
            sha256 = firstString(src, "sha256", "sha_256"),
            minVersionCode = minCode
        )
    }

    private fun serverMessage(json: JSONObject?): String? {
        if (json == null) return null
        return firstString(json, "message", "error", "erro", "mensagem", "detail")
            .ifBlank { null }
    }

    private fun firstString(json: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = json.optString(k, "")
            if (v.isNotBlank() && v != "null") return v
        }
        return ""
    }

    /** expires_at em epoch s, epoch ms ou ISO-8601. 0 = sem vencimento. */
    private fun parseExpiry(json: JSONObject): Long {
        val keys = listOf("expiresAt", "expires_at", "valid_until", "expira_em", "expiry")
        for (k in keys) {
            if (!json.has(k) || json.isNull(k)) continue
            val num = json.optLong(k, 0L)
            if (num > 0) return if (num < 10_000_000_000L) num * 1000 else num
            val text = json.optString(k, "").trim()
            if (text.isNotBlank()) {
                runCatching { Instant.parse(text).toEpochMilli() }
                    .getOrNull()?.let { return it }
                text.toLongOrNull()?.let { return if (it < 10_000_000_000L) it * 1000 else it }
            }
        }
        // Alternativa: validade em dias a partir de agora.
        val days = json.optLong("days_left", json.optLong("valid_days", 0L))
        if (days > 0) return System.currentTimeMillis() + days * 86_400_000L
        return 0L
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
