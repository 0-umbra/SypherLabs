import { sendJson } from '../httpHelpers.mjs';

export function handleHealth(req, res, { config, catalogService }) {
  return sendJson(res, 200, {
    status: 'ok',
    service: 'sypher-cloud-gateway',
    version: '0.4.0',
    storageDriver: config.databaseUrl ? 'postgres' : 'sqlite',
    configuredProviders: catalogService.configuredProviderNames(),
    timestampEpochMs: Date.now(),
  });
}
