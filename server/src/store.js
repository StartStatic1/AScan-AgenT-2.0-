'use strict';
const fs = require('node:fs');
const path = require('node:path');

// Store JSON simples (padrão BotanDrive): arquivo único, escrita atômica
// (tmp + rename) para nunca corromper se o processo cair no meio do save.
class Store {
  constructor(file, defaults) {
    this.file = file;
    this.defaults = defaults;
    this.state = this.load();
  }

  load() {
    try {
      const raw = fs.readFileSync(this.file, 'utf8');
      const parsed = JSON.parse(raw);
      return { ...structuredClone(this.defaults), ...parsed };
    } catch (err) {
      if (err.code !== 'ENOENT') throw err;
      const state = structuredClone(this.defaults);
      this.state = state;
      this.save();
      return state;
    }
  }

  save() {
    fs.mkdirSync(path.dirname(this.file), { recursive: true });
    const tmp = `${this.file}.tmp-${process.pid}`;
    fs.writeFileSync(tmp, JSON.stringify(this.state, null, 2), { mode: 0o600 });
    fs.renameSync(tmp, this.file);
  }
}

module.exports = { Store };
