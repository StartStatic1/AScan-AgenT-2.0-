# AScan Agent — Native (Kotlin)

App Android **nativo** com Jetpack Compose. Roda em paralelo ao APK Kivy antigo.

## Pacote

- `applicationId`: `com.ascan.ascanagent` (mesmo do Kivy → update futuro por cima)
- Versão: `2.0.29-native`

## Funcionalidades

- UI roxa estilo moderno (Compose Material 3)
- Lista dinâmica de servidores (adicionar/remover, status do Testar por servidor)
- Combo online via GitHub `combos/`
- 5 modos de ataque — o **Bypass** usa headers avançados de navegador,
  User-Agent aleatório, HTTPS primeiro, backoff exponencial em 403/429 e
  pausa anti-bloqueio (cooldown) em vez de abandonar o servidor
- Threads configuráveis
- Proxy online / direto (com saúde por proxy)
- Hits em tempo real + ranking
- Configuração salva entre reinícios (servidores, modo, threads, apelido,
  combos online carregados)
- Salvamento em `Download/AScan_App/HITS`
- Atualização interna com verificação SHA-256 do APK
- M3U copiado para a área de transferência

## Build

```bash
cd android-native
gradle assembleRelease
```

A assinatura é a mesma de sempre (keystore `ascan`, via GitHub Secrets no
CI) — o app instalado atualiza por cima sem reinstalar.

Workflow: `.github/workflows/build-native.yml`

O projeto **Kivy** (`main.py`) continua intacto na raiz.
