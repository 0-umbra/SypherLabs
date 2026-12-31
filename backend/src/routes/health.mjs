import { sendJson } from '../httpHelpers.mjs';

export async function handleHealth(req, res, { store, config, catalogService }) {
  const dbOk = typeof store?.ping === 'function' ? await store.ping() : true;
  const status = dbOk ? 200 : 503;
  return sendJson(res, status, {
    status: dbOk ? 'ok' : 'degraded',
    service: 'sypher-cloud-gateway',
    version: '0.5.0',
    storageDriver: config.databaseUrl ? 'postgres' : 'sqlite',
    database: {
      ok: dbOk,
    },
    trustProxy: config.trustProxy,
    configuredProviders: catalogService.configuredProviderNames(),
    timestampEpochMs: Date.now(),
  });
}
