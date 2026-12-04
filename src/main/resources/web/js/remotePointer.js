// Canonical identity and read entry point for remote files.
// Pointer is always { device, path }; never turn it into a local filesystem path.
import { remotePointerUrl, fetchRemotePointerBlob } from './mdImagePass.js';

export function canonicalRemotePointer(value, path) {
  const pointer = typeof value === 'object' && value !== null
    ? value
    : { device: value, path };
  const device = typeof pointer.device === 'string' ? pointer.device.trim() : '';
  const sourcePath = typeof pointer.path === 'string' ? pointer.path : '';
  if (!device || !sourcePath) throw new Error('Remote pointer requires device and path');
  // Reuse the byte route's strict path validation before accepting an identity.
  remotePointerUrl(device, sourcePath);
  return Object.freeze({ device, path: sourcePath });
}

/** Read a canonical pointer through the authenticated, browse-scoped byte route. */
export async function readRemotePointer(value, signal) {
  const pointer = canonicalRemotePointer(value);
  const result = await fetchRemotePointerBlob(pointer.device, pointer.path, signal);
  return { ...result, pointer };
}

/** Stable identity key for maps and serialized references. */
export function remotePointerKey(value) {
  const pointer = canonicalRemotePointer(value);
  return `${pointer.device}\0${pointer.path}`;
}
