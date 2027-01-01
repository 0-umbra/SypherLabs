import { buildQuotaPayload, requireAuth, sendJson } from '../httpHelpers.mjs';

export async function handleModels(req, res, { store, config, catalogService, cooldownRegistry = null, url }) {
  const auth = await requireAuth(req, store, config, { allowGuest: true });
  const forceRefresh = url.searchParams.get('refresh') === 'true';
  if (cooldownRegistry && typeof cooldownRegistry.syncFromStore === 'function') {
    await cooldownRegistry.syncFromStore();
  }
  const catalog = await catalogService.getCatalog({ forceRefresh });
  const quota = await buildQuotaPayload(store, config, auth);

  return sendJson(res, 200, {
    status: catalog.status,
    billingMode: catalog.billingMode,
    configuredProviders: catalog.configuredProviders,
    sources: catalog.sources,
    models: catalog.models,
    warnings: catalog.warnings,
    refreshedAtEpochMs: catalog.refreshedAtEpochMs,
    quota,
  });
}
