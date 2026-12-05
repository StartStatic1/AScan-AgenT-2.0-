# Tutorial — AScan AgenT (v2.0.30)

## O que é o app?

O AScan AgenT testa uma lista de usuários e senhas (o "combo") em servidores de IPTV Xtream e mostra quais logins funcionam. Os que funcionam aparecem como **HITS**.

Simples assim: você coloca os servidores, coloca o combo, aperta SCAN e o app faz o resto.

> Versão deste tutorial: **2.0.30-native**.

---

## 1. Instalar e atualizar

- **Primeira vez:** baixe o APK em https://github.com/StartStatic1/AScan-AgenT-2.0-/releases e instale no celular. Se o Android perguntar, permita a instalação.
- **Atualizar:** quando abrir o app e aparecer a janela **"Atualização 2.0.30-native"**, toque em **Atualizar**. O app baixa o APK novo, confere a assinatura e abre o instalador. Se quiser deixar para depois, toque em **Depois**.

---

## 2. Configurar — a tela CONFIG

É a primeira parte da tela. Tudo que você preencher aqui fica salvo, mesmo se fechar o app.

### 1) Apelido

Escreva um nome para identificar os seus hits. Exemplo: `Rafaela`. Ele aparece junto com cada hit que o app encontrar.

### 2) Servidores

Digite um servidor por campo, no formato `host:porta`. Exemplo:

```
http://flixtotal.sbs
```

- Toque em **+ Adicionar servidor** para colocar outro.
- Dá para colocar até **10 servidores**.
- O lixinho do lado do campo apaga aquele servidor.
- Dica: use o endereço completo, com `http://` ou `https://`. Se não souber a porta, deixe a que o servidor usa (geralmente `:80` ou `:8080`).

### 3) Threads

É quantas verificações o app faz ao mesmo tempo. Comece com **20**. Se o celular for fraco ou a internet for lenta, baixe para 10. Se for um celular forte, pode subir — mas threads demais fazem o servidor bloquear mais rápido.

### 4) Modo

É o jeito que o app vai testar. Toque no campo **Modo** e escolha:

- **Padrão** — o modo normal. Bom para servidores comuns, sem proteção.
- **Adaptativo** — o app ajusta sozinho a velocidade conforme o servidor reage. É o modo recomendado para começar.
- **Bypass** — para servidor difícil, que bloqueia ou tem proteção na frente. Ele varia o navegador, usa cookies e tenta de novo com calma. É mais lento, mas acerta mais.
- **Camaleão** — varia a identidade a cada tentativa. Bom quando o servidor bloqueia por reconhecer o app.
- **Furtivo** — o mais devagar e discreto de todos. Use quando o servidor bloqueia fácil.

Regra simples: **servidor normal → Adaptativo. Servidor difícil → Bypass.**

### 5) Ordem

- **Sequencial** — testa um servidor por vez, do primeiro ao último.
- **Paralelo** — testa todos os servidores ao mesmo tempo. É mais rápido, mas pesa mais na internet.

### 6) Botão Testar

Antes de rodar o scan, toque em **Testar**. O app confere se cada servidor está respondendo de verdade. Só vale a pena rodar o scan nos servidores que o teste mostrar como ONLINE.

---

## 3. Combos — a tela COMBOS

O combo é o arquivo `.txt` com os logins, um por linha, no formato `usuario:senha`. Exemplo:

```
Maria123:senha123
Joao456:abc123
```

Dá para carregar até **3 arquivos** de uma vez.

- **Baixar do GitHub** — escolhe um combo que já está no repositório do app e baixa.
- **Arquivo do celular** — escolhe um arquivo `.txt` que está no seu celular.
- **Atualizar** — atualiza a lista de combos do GitHub.
- **Limpar** — tira os combos carregados (os arquivos no celular não são apagados).

Embaixo aparece o total de linhas. Exemplo: `Total: 134456`.

### Modo combo

- **Fila (1 por vez)** — testa um arquivo inteiro, depois o outro. Na tela aparece `Combo 1/2`, depois `Combo 2/2`.
- **Misturado** — junta todos os arquivos num lote só. Na tela aparece `multi_2` (o 2 é a quantidade de arquivos) e o app testa as linhas dos dois ao mesmo tempo. Linhas repetidas nos arquivos são testadas só uma vez.

---

## 4. Proxy — a tela PROXY

Proxy é um endereço no meio do caminho que esconde o seu IP. Serve para o servidor não bloquear você.

- **Online** — baixa proxies de listas públicas e **só fica com os que passaram no teste e estão vivos**. Morto não entra.
- **Offline** — você cola a sua própria lista, no formato `ip:porta`, um por linha.
- **Repo** — carrega os proxies que estão na pasta `proxies` do repositório.
- **Limpar** — tira os proxies e o scan volta a ser direto, sem proxy.

Em cima aparece quantos proxies estão carregados. Exemplo: `2000 proxies`.

Dica: proxy ajuda em servidor que bloqueia, mas deixa o teste mais lento. Se o servidor não bloqueia, pode rodar sem proxy.

---

## 5. Rodar o scan e ler a tela

Toque no botão grande **SCAN**. Enquanto roda, ele vira **PARAR**.

- **PAUSAR** — pausa e continua de onde parou.
- **COPIAR** — copia todos os hits encontrados.
- **M3U** — copia os links M3U dos hits.

### STATS

É o resumo do scan, com uma barra de progresso em porcentagem.

- **Checks** — quantos logins já foram testados.
- **Hits** — quantos funcionaram.
- **CPM** — quantos testes por minuto. Quanto maior, mais rápido.
- **403** — quantas vezes o servidor negou o acesso.
- **429** — quantas vezes o servidor pediu para ir mais devagar.
- **TO** — quantas vezes o servidor não respondeu a tempo (timeout).

Embaixo da barra aparece algo como `3048 checks · 80s · Combo 1/1: multi_2`. É o total de testes, o tempo e qual combo está rodando.

### RANKING

Mostra cada servidor e o estado dele:

- **ON** (verde) — servidor online e com hits.
- **SCAN** (roxo) — está sendo testado agora.
- **PROT** (amarelo) — o servidor está se protegendo (bloqueio ou firewall). O app espera um pouco e tenta de novo sozinho.
- **COOLDOWN** (amarelo) — pausa forçada, tipo `pausa 30s`. É o app respeitando o servidor para não ser bloqueado de vez.
- **OFF** (vermelho) — o servidor não respondeu. Pode estar fora do ar, com o endereço errado ou bloqueando tudo.
- **WAIT** — esperando a vez dele.

### HITS

Aqui aparecem os logins que funcionaram. Cada cartão mostra:

- O selo **PREMIUM** (se a conta for premium).
- O servidor, o usuário e a senha.
- Se está ONLINE, o plano e quantas telas (exemplo: `0/1`).
- A data de vencimento e quantos dias faltam (exemplo: `25/12/2026 · 20 d`).
- O apelido que você colocou.

Para achar um hit, use **Buscar hit (usuário ou servidor)**. Dá para filtrar por servidor no botão ao lado e ordenar por validade. O botão **Ver mais (+30)** mostra mais hits.

### LOG

Mostra tudo que o app está fazendo, linha por linha. O botão **Ver mais (+20)** mostra as linhas mais antigas.

---

## 6. O que fazer com os hits

Os hits são salvos sozinhos na pasta **Download/AScan_App/HITS** do celular:

- Um arquivo por servidor (exemplo: `05-12_flixtotal_sbs.txt`).
- Um arquivo geral com todos: `HITS_GERAL.txt`.

Para usar na hora:

- Toque em **COPIAR** para copiar todos os hits da tela.
- Toque em **M3U** para copiar os links M3U dos hits.
- No cartão de cada hit, o botão **Copiar** copia só aquele login.

---

## 7. Dicas para conseguir mais hits

1. **Use o modo Bypass em servidor difícil.** Servidor com proteção precisa de Bypass ou Camaleão, não de Padrão.
2. **Deixe a 2ª passada terminar.** Quando o scan termina, o app testa de novo as credenciais que ficaram incertas (timeout, 403, 429). Não pare o app antes — é ali que aparecem hits que a primeira passada perdeu.
3. **Teste mais de um endereço do mesmo servidor.** O app tenta vários caminhos de login sozinho, mas se o servidor estiver OFF, nenhum caminho funciona. Confira o endereço com o botão **Testar**.
4. **Use o proxy Online em servidor que bloqueia.** Proxy vivo ajuda a não ser bloqueado. E o Online da 2.0.30 só traz proxy testado.
5. **Comece com 20 threads.** Se aparecer muito 429, baixe para 10 ou mude para o modo Adaptativo e deixe o app ajustar.
6. **Combo bom vale mais que combo grande.** Um combo com logins reais daquele tipo de painel acerta mais que um arquivo gigante com logins aleatórios.
7. **Rode em horário de pouco movimento.** De madrugada o servidor responde mais rápido e bloqueia menos.

---

## Perguntas frequentes

**O que é timeout (TO)?**
É quando o servidor demora demais para responder e o app desiste daquela tentativa. Não quer dizer que a senha está errada — a credencial vai para a 2ª passada no final do scan.

**O que é WAF?**
WAF é o "segurança" do servidor, um firewall que barra robôs e testes. Quando aparece `PROT` ou `WAF` no ranking, é ele agindo. O modo Bypass e o proxy ajudam a passar por ele.

**Por que um servidor fica OFF?**
Porque ele não respondeu nenhuma vez. Pode estar fora do ar, com o endereço ou a porta errada, ou bloqueando todas as conexões. Confira o endereço e toque em **Testar** antes de rodar o scan.

**Por que deu 0 hits? Isso quer dizer que o combo é ruim?**
Não necessariamente. Pode ser o servidor OFF, o modo errado para aquele servidor, bloqueio por WAF, ou o combo realmente não tem nenhum login daquele painel. Antes de descartar o combo, tente outro servidor, mude para Bypass e deixe a 2ª passada terminar.

**O app apaga meus arquivos de combo?**
Não. O botão **Limpar** só tira o combo da tela. O arquivo continua no celular.

**Os hits somem se eu fechar o app?**
Não. Os hits ficam salvos em **Download/AScan_App/HITS** e também na pasta do app. Só a lista da tela é limpa quando você toca em **Limpar** nos HITS.

---

*AScan AgenT — v2.0.30-native. Dúvidas e sugestões: https://github.com/StartStatic1/AScan-AgenT-2.0-*
