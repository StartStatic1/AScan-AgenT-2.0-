# AScan — auto-deploy (GitHub instala sozinho, sem Termux)

Depois de ligar uma vez, cada build novo no GitHub se instala sozinho no
servidor de licenças: servidor novo + APK novo no ar, e o app anuncia a
atualização. Você não cola mais comando no Termux a cada versão.

## Ligar (uma vez só)

### 1. Última atualização manual no Termux (1 comando)

Cola o comando do pacote `ascan-server-blindagem.tar.gz` que a Muse te
passar. Essa versão já traz o auto-deploy dentro dela — é a última vez
que você atualiza o servidor na mão. Licenças, combos, proxies e o token
do painel são preservados.

### 2. Copiar o token no painel

1. Abre `https://ascan.streamflixvip.online/admin` e entra com seu token.
2. No card **🚀 Auto-deploy (GitHub)**, toca em **Mostrar token do deploy**.
3. Toca em **Copiar token**.

Esse token é só do deploy (não é o token do painel) e só aparece nesse
painel, depois do login. Não manda ele pra ninguém além do passo 3, e
não manda print dele.

### 3. Colar no GitHub

1. Abre o repositório do AScan no GitHub.
2. **Settings → Secrets and variables → Actions → New repository secret**.
3. Nome: `ASCAN_DEPLOY_TOKEN` — Valor: cola o token copiado.
4. **Add secret**.

### Pronto 🎉

No próximo push (app ou `server/`), o GitHub compila o APK, empacota
servidor + APK e manda pro servidor, que:

- confere o token e os hashes de todos os arquivos;
- roda os testes do servidor novo **antes** de trocar qualquer coisa
  (se algum teste falhar, **nada muda** e o erro aparece no log do Actions);
- guarda backup do código e do APK atuais;
- troca tudo preservando licenças, combos, proxies e tokens, anuncia a
  versão nova e reinicia sozinho.

Pra conferir: no painel, o card Auto-deploy mostra a versão e a hora do
último deploy. Sem o secret configurado, o build **não falha** — ele só
pula o deploy e avisa no log.

## Se algo der errado: rollback (1 comando)

Volta pro código e APK de antes do último deploy (licenças não são
tocadas):

```bash
bash /root/ascan-server/data/rollback.sh
```

## Bom saber

- **Versão mínima:** o workflow anuncia `min_version: 2.1.0-native` por
  enquanto. Pra matar uma versão antiga, sobe esse valor no
  `.github/workflows/build-native.yml` (ou ajusta no painel).
- **Mensagem de atualização:** sai do `NOVIDADES.txt` na raiz do repo —
  texto simples pro usuário, nunca mensagem de commit.
- **Assinatura do APK:** continua a mesma (keystore dos secrets). O APK
  precisa ter a mesma assinatura do app instalado, senão o Android
  recusa atualizar por cima.
- **Não usa mais Termux pra atualizar** o AScan: quem manda agora é o
  auto-deploy, que sobrescreve `src/`, `public/`, `test/` e o APK
  publicado. `data/` (licenças/combos) nunca é tocado pelo deploy.
- **Trocar o token** (se vazar): apaga `/root/ascan-server/data/deploy-token`
  no VPS, reinicia (`pm2 restart ascan-licencas`), copia o token novo no
  painel e atualiza o secret no GitHub.
- Os backups ficam em `/root/ascan-server/data/deploy-backups/` (últimos 5).
