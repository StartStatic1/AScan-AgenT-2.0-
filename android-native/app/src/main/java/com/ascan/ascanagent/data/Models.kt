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
    val sha256: String = "",
    /** Versão mínima obrigatória (versionCode). 0 = sem mínimo. */
    val minVersionCode: Int = 0
)

object AppConfig {
    // Fonte unica: versionName/versionCode do build.gradle.kts.
    // (Hardcoded aqui causou o loop da 2.1.5: APK novo se anunciando
    // como 2.1.4 e o popup de atualizacao voltando sempre.)
    val VERSION: String get() = com.ascan.ascanagent.BuildConfig.VERSION_NAME
    val VERSION_CODE: Int get() = com.ascan.ascanagent.BuildConfig.VERSION_CODE
    const val TELEGRAM = "https://t.me/+UfgoBcTQpwBlMDMx"
    const val MAX_COMBOS = 3

    /**
     * Servidor de licenças/recursos, embutido no APK. NUNCA aparece na
     * tela de ativação (só o código é digitado) e não é editável pelo
     * usuário. Configurável no build (env ASCAN_SERVER_BASE ->
     * BuildConfig), com este placeholder como padrão.
     *
     * Combos, proxies e atualização vêm TODOS daqui, atrás da licença.
     * Nenhuma referência a repositório de origem existe no app.
     */
    val SERVER_BASE: String get() = com.ascan.ascanagent.BuildConfig.ASCAN_SERVER_BASE

    /**
     * SHA-256 (hex) do certificado de assinatura oficial — placeholder
     * configurável no build (env ASCAN_SIGNING_SHA256). Vazio = ainda
     * não preenchido: o app manda o hash real ao servidor na ativação/
     * revalidação e o servidor pode barrar assinatura desconhecida.
     * Preenchido = APK reassinado (mod) nem ativa.
     * Obter com: keytool -list -v -keystore <keystore> (campo SHA256,
     * sem os dois-pontos), ou do APK assinado com apksigner verify
     * --print-certs.
     */
    val EXPECTED_SIGNING_SHA256: String
        get() = com.ascan.ascanagent.BuildConfig.ASCAN_SIGNING_SHA256
}
