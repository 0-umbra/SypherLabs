import { PostgresStore } from './postgresStore.mjs';
import { SqliteStore } from './sqliteStore.mjs';

export function createStore(config) {
  if (config.databaseUrl) {
    return new PostgresStore(config.databaseUrl, {
      sslMode: config.pgSslMode,
      statementTimeoutMs: config.databaseStatementTimeoutMs,
      nodeEnv: config.nodeEnv,
      trustedInternalHosts: config.pgTrustedInternalHosts,
    });
  }
  return new SqliteStore(config.sqlitePath);
}
