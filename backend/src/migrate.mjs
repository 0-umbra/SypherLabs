import { loadConfig } from './config.mjs';
import { createStore } from './db/createStore.mjs';

const config = loadConfig(process.env);
const store = createStore(config);
await store.migrate();
await store.close();
console.log(
  `[sypher-cloud] Migrations verified for ${config.databaseUrl ? 'postgres' : `sqlite (${config.sqlitePath})`}.`,
);
