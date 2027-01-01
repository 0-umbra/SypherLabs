import { sendJson } from '../httpHelpers.mjs';

export async function handleHealth(req, res, { store, config, catalogService, cooldownRegistry = null }) {
  const dbOk = typeof store?.ping === 'function' ? await store.ping() : true;
  if (dbOk && cooldownRegistry && typeof cooldownRegistry.syncFromStore === 'function') {
    await cooldownRegistry.syncFromStore();
  }
  const status = dbOk ? 200 : 503;
  const configuredProviders = catalogService.configuredProviderNames();
  return sendJson(res, status, {
    status: dbOk ? 'ok' : 'degraded',
    service: 'sypher-cloud-gateway',
    version: '0.5.0',
    billingMode: config.billingMode,
    storageDriver: config.databaseUrl ? 'postgres' : 'sqlite',
    database: {
      ok: dbOk,
    },
    trustProxy: config.trustProxy,
    configuredProviders,
    sources: configuredProviders.map((sourceId) =>
      cooldownRegistry
        ? cooldownRegistry.getSourceSummary(sourceId)
        : {
            sourceId,
            availabilityState: 'available',
            cooldownUntilEpochMs: null,
            cooldownReason: null,
            dailyRemainingHint: null,
          },
    ),
    blockedSources: (config.billingStatus?.blockedSources ?? []).map((b) => ({
      sourceId: b.sourceId,
      reason: b.reason,
    })),
    timestampEpochMs: Date.now(),
  });
}
