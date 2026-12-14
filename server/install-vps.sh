#!/bin/bash
# AScan licenças — instala/atualiza no VPS. Idempotente: rodar de novo não
# apaga licenças (data/db.json) nem troca o token do painel.
set -e
cd "$(dirname "$0")"
DEST=/root/ascan-server
mkdir -p "$DEST/data/resources"
# copia código sem sobrescrever dados/recursos reais já existentes
cp -r src public test package.json "$DEST/"
for f in combos.txt proxies.txt update.json; do
  [ -f "$DEST/data/resources/$f" ] || cp "data/resources/$f" "$DEST/data/resources/$f"
done
# token do painel: gera uma vez, fica só no VPS
if [ ! -f /root/.ascan-admin ]; then
  openssl rand -hex 32 > /root/.ascan-admin
  chmod 600 /root/.ascan-admin
fi
# recursos reais: busca até completar uma vez (marcador .combos-ok).
# Baixa pra arquivo temporário e só troca no fim: se cair no meio
# (ex.: nome de arquivo com acento), o combos.txt atual não fica truncado
# e rodar de novo tenta outra vez.
if [ ! -f "$DEST/data/resources/.combos-ok" ]; then
  if python3 - "$DEST/data/resources/combos.txt.tmp" <<'PY'
import json,sys,urllib.request,urllib.parse
api="https://api.github.com/repos/StartStatic1/AScan-AgenT-2.0-/contents/combos"
req=urllib.request.Request(api,headers={"User-Agent":"ascan-server"})
files=[f for f in json.load(urllib.request.urlopen(req,timeout=30))
       if f['name'].endswith('.txt')]
if not files:
    sys.exit("nenhum combo encontrado")
with open(sys.argv[1],'w',encoding='utf-8') as out:
    for f in files:
        # download_url pode vir com acento/espaço (ex.: "usuários.txt"):
        # sem quote o urllib quebra com UnicodeEncodeError (ascii)
        url=urllib.parse.quote(f['download_url'],safe=':/?&=%')
        print("combo:",f['name'],flush=True)
        data=urllib.request.urlopen(url,timeout=120).read()
        out.write(f"# === {f['name'][:-4]} ===\n")
        out.write(data.decode('utf-8','ignore'))
        out.write("\n")
print("combos baixados:",len(files))
PY
  then
    mv "$DEST/data/resources/combos.txt.tmp" "$DEST/data/resources/combos.txt"
    touch "$DEST/data/resources/.combos-ok"
  else
    rm -f "$DEST/data/resources/combos.txt.tmp"
    echo "AVISO: combos não baixaram agora; rode o instalador de novo depois."
  fi
fi
if grep -q Placeholder "$DEST/data/resources/proxies.txt" 2>/dev/null || [ ! -s "$DEST/data/resources/proxies.txt" ]; then
  if curl -sf "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=5000&country=BR,US,DE,NL,FR" -o "$DEST/data/resources/proxies.txt.tmp" && [ -s "$DEST/data/resources/proxies.txt.tmp" ]; then
    mv "$DEST/data/resources/proxies.txt.tmp" "$DEST/data/resources/proxies.txt"
  else
    rm -f "$DEST/data/resources/proxies.txt.tmp"
    echo "AVISO: proxies não baixaram agora."
  fi
fi
# APK da versao atual hospedado no proprio servidor (app nao ve origem):
# baixa o release, calcula SHA-256 e publica update.json apontando pra ca.
ASSET_URL="https://github.com/StartStatic1/AScan-AgenT-2.0-/releases/download/native-latest/AScan-Agent.apk"
if curl -sfL "$ASSET_URL" -o "$DEST/data/resources/AScan-Agent.apk.tmp" && [ -s "$DEST/data/resources/AScan-Agent.apk.tmp" ]; then
  mv "$DEST/data/resources/AScan-Agent.apk.tmp" "$DEST/data/resources/AScan-Agent.apk"
  SHA=$(sha256sum "$DEST/data/resources/AScan-Agent.apk" | cut -d' ' -f1)
  cat > "$DEST/data/resources/update.json" <<JSON
{"version":"2.1.2-native","min_version":"2.1.0-native","apk_url":"/api/app/resources/apk","sha256":"$SHA","message":"Correcao do combo online (travava e fechava). Atualize!"}
JSON
  echo "APK publicado no servidor (sha256 $SHA)"
else
  rm -f "$DEST/data/resources/AScan-Agent.apk.tmp"
  echo "AVISO: APK nao baixou; update.json nao foi alterado."
fi
# Settings ja gravadas no db.json NAO pegam o env novo: atualiza direto.
# (era por isso que latestVersion continuava 2.1.0 e nao vinha update)
if [ -f "$DEST/data/db.json" ]; then
  python3 - "$DEST/data/db.json" <<'PYEOF'
import json,sys
path=sys.argv[1]
with open(path,encoding='utf-8') as f: db=json.load(f)
st=db.setdefault('settings',{})
st['minVersion']='2.1.0-native'
st['latestVersion']='2.1.2-native'
st['updateMessage']='Correcao do combo online (travava e fechava). Atualize!'
with open(path,'w',encoding='utf-8') as f: json.dump(db,f,ensure_ascii=False,indent=2)
print("settings: min",st['minVersion'],"latest",st['latestVersion'])
PYEOF
fi
cd "$DEST"
# PM2: startOrRestart só aceita arquivo ecosystem (com script solto ele
# quebra em "reading 'deploy'"). O token é lido do arquivo, não fica no código.
cat > ecosystem.config.cjs <<'ECO'
const fs = require('fs');
let token = '';
try { token = fs.readFileSync('/root/.ascan-admin', 'utf8').trim(); } catch {}
module.exports = {
  apps: [{
    name: 'ascan-licencas',
    script: 'src/server.js',
    cwd: '/root/ascan-server',
    env: {
      ADMIN_TOKEN: token,
      PORT: 8791,
      HOST: '127.0.0.1',
      TRUST_PROXY: '1',
      MIN_VERSION: '2.1.0-native',
      LATEST_VERSION: '2.1.2-native',
    },
  }],
};
ECO
chmod 600 ecosystem.config.cjs
pm2 delete ascan-licencas >/dev/null 2>&1 || true
pm2 startOrRestart ecosystem.config.cjs --only ascan-licencas --update-env
pm2 save
sleep 1
curl -s http://127.0.0.1:8791/healthz; echo
# nginx + HTTPS
if [ ! -f /etc/nginx/sites-available/ascan ]; then
  cat > /etc/nginx/sites-available/ascan <<'NGINX'
server {
  listen 80;
  server_name ascan.streamflixvip.online;
  location / {
    proxy_pass http://127.0.0.1:8791;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
  }
}
NGINX
  ln -sf /etc/nginx/sites-available/ascan /etc/nginx/sites-enabled/ascan
  nginx -t && systemctl reload nginx
  certbot --nginx -d ascan.streamflixvip.online --non-interactive --agree-tos --register-unsafely-without-email || certbot --nginx -d ascan.streamflixvip.online
fi
echo "OK: https://ascan.streamflixvip.online/admin"
echo "Token do painel: ja guardado em /root/.ascan-admin (nao imprimir/printar)"
