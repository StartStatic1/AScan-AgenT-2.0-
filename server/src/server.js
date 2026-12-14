'use strict';
const { createApp } = require('./app');

const port = Number(process.env.PORT || 8791);
const host = process.env.HOST || '127.0.0.1';

const { server } = createApp();
server.listen(port, host, () => {
  console.log(`AScan licenças/painel ouvindo em http://${host}:${port} (painel: /admin)`);
});
