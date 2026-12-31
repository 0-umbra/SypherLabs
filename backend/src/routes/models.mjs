import { buildQuotaPayload, requireAuth, sendJson } from '../httpHelpers.mjs';

export async function handleModels(req, res, { store, config, catalogService, url }) {
  const auth = await requireAuth(req, store, config, { allowGuest: true });
  const forceRefresh = url.searchParams.get('refresh') === 'true';
  const catalog = await catalogService.getCatalog({ forceRefresh });
  const quota = await buildQuotaPayload(store, config, auth);

  return sendJson(res, 200, {
    status: catalog.status,
    configuredProviders: catalog.configuredProviders,
    models: catalog.models,
    warnings: catalog.warnings,
    refreshedAtEpochMs: catalog.refreshedAtEpochMs,
    quota,
  });
}
