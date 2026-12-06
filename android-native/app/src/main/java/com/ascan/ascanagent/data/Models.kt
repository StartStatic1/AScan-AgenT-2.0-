package com.ascan.ascanagent.data

data class Credential(val user: String, val pass: String)

data class ComboSlot(
    val name: String,
    val items: List<Credential>,
    val source: String
)

data class Hit(
    val server: String,
    val user: String,
    val pass: String,
    val status: String,
    val plan: String,
    val connections: String,
    val created: String,
    val expires: String,
    val daysLeft: String,
    val m3u: String,
    val epg: String,
    val combo: String,
    val unlimited: Boolean,
    val text: String,
    val nick: String = "",
    val liveCount: Int = -1,
    val seriesCount: Int = -1,
    val vodCount: Int = -1,
    val timeMs: Long = System.currentTimeMillis()
)

data class ServerStatus(
    val host: String,
    val state: String,
    val hits: Int = 0,
    val detail: String = "",
    val progress: Float = 0f
)

data class ScanStats(
    val checks: Int = 0,
    val hits: Int = 0,
    val unlimited: Int = 0,
    val errors403: Int = 0,
    val errors429: Int = 0,
    val timeouts: Int = 0,
    val cpm: Int = 0,
    val progress: Float = 0f,
    val elapsedSec: Long = 0,
    val totalCombo: Int = 0,
    val proxies: Int = 0,
    val comboProgress: String = ""
)

enum class AtkMode(val label: String, val timeoutSec: Long, val delayMs: Long, val retries: Int, val jitterMs: Long) {
    PADRAO("Padrao", 5, 0, 2, 50),
    ADAPTATIVO("Adaptativo", 4, 0, 2, 100),
    FURTIVO("Furtivo", 7, 250, 2, 400),
    CAMALEAO("Camaleao", 5, 80, 2, 250),
    BYPASS("Bypass", 6, 120, 3, 200)
}

enum class ScanOrder(val label: String) {
    SEQUENCIAL("Sequencial"),
    PARALELO("Paralelo")
}

enum class ComboMode(val label: String) {
    FILA("Fila (1 por vez)"),
    MISTURADO("Misturado")
}

data class ProbeResult(
    val host: String,
    val state: String,
    val detail: String
)

data class RemoteVersion(
    val version: String,
    val minVersion: String,
    val force: Boolean,
    val apkUrl: String,
    val message: String,
    val sha256: String = ""
)

object AppConfig {
    const val VERSION = "2.0.31-native"
    const val VERSION_CODE = 231
    const val TELEGRAM = "https://t.me/+UfgoBcTQpwBlMDMx"
    const val REPO_OWNER = "StartStatic1"
    const val REPO_NAME = "AScan-AgenT-2.0-"
    const val MAX_COMBOS = 3

    /**
     * Hosts montados em runtime a partir de Base64: nenhum literal
     * de host no codigo-fonte (o app nao divulga a origem).
     * A hospedagem continua a mesma; so a leitura estatica some.
     */
    private fun dec(b64: String): String =
        String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8).trim()

    private val GH_API: String by lazy { dec("YXBpLmdpdGh1Yi5jb20=") }
    private val GH_RAW: String by lazy { dec("cmF3LmdpdGh1YnVzZXJjb250ZW50LmNvbQ==") }

    /** Monta URL da API (host ofuscado). */
    fun apiUrl(path: String): String = "https://$GH_API$path"

    /** Monta URL de conteudo raw (host ofuscado). */
    fun rawUrl(path: String): String = "https://$GH_RAW$path"

    val COMBOS_API: String get() = apiUrl("/repos/$REPO_OWNER/$REPO_NAME/contents/combos")
    val COMBOS_RAW: String get() = rawUrl("/$REPO_OWNER/$REPO_NAME/main/combos/")
    val PROXIES_API: String get() = apiUrl("/repos/$REPO_OWNER/$REPO_NAME/contents/proxies")
    val VERSION_URL: String get() = rawUrl("/$REPO_OWNER/$REPO_NAME/main/version.json")
}
