/**
 * A random id. Not crypto.randomUUID(): browsers only provide it in secure contexts
 * (HTTPS or localhost), and Shipyard is often opened over plain HTTP on the LAN.
 */
export function randomId(): string {
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}
