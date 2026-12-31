import { PostgresStore } from './postgresStore.mjs';
import { SqliteStore } from './sqliteStore.mjs';

export function createStore(config) {
  if (config.databaseUrl) {
    return new PostgresStore(config.databaseUrl);
  }
  return new SqliteStore(config.sqlitePath);
}
