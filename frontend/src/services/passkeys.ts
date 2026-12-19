import type { PasskeyCeremonyOptions } from './types';

interface CredentialDescriptorJson {
  id: string;
  type?: 'public-key';
  transports?: AuthenticatorTransport[];
}

function decodeBase64Url(value: string): ArrayBuffer {
  if (!value) throw new Error('The server returned an invalid passkey challenge.');
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/');
  const binary = atob(base64 + '='.repeat((4 - (base64.length % 4)) % 4));
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return bytes.buffer;
}

function encodeBase64Url(value: ArrayBuffer): string {
  const bytes = new Uint8Array(value);
  let binary = '';
  for (let start = 0; start < bytes.length; start += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(start, Math.min(start + 0x8000, bytes.length)));
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function decodeDescriptors(value: unknown): PublicKeyCredentialDescriptor[] | undefined {
  if (!Array.isArray(value)) return undefined;
  return (value as CredentialDescriptorJson[]).map((descriptor) => ({
    ...descriptor,
    id: decodeBase64Url(descriptor.id),
  })) as PublicKeyCredentialDescriptor[];
}

function publicKeyOptions(options: PasskeyCeremonyOptions): Record<string, unknown> {
  const publicKey = options.options.publicKey;
  if (!publicKey || typeof publicKey.challenge !== 'string') {
    throw new Error('The server returned invalid passkey options.');
  }
  return publicKey;
}

export function isPasskeySupported(): boolean {
  return typeof window !== 'undefined' && window.isSecureContext
    && typeof navigator !== 'undefined' && !!navigator.credentials
    && typeof PublicKeyCredential !== 'undefined';
}

/** Decode server Base64URL fields, invoke WebAuthn, and serialize the binary browser response for the API. */
export async function createPasskey(options: PasskeyCeremonyOptions): Promise<Record<string, unknown>> {
  const serverPublicKey = publicKeyOptions(options);
  const user = serverPublicKey.user as { id: string; [key: string]: unknown } | undefined;
  if (!user || typeof user.id !== 'string') throw new Error('The server returned invalid passkey user data.');

  const publicKey = {
    ...serverPublicKey,
    challenge: decodeBase64Url(serverPublicKey.challenge as string),
    user: { ...user, id: decodeBase64Url(user.id) },
    excludeCredentials: decodeDescriptors(serverPublicKey.excludeCredentials),
  } as unknown as PublicKeyCredentialCreationOptions;
  const credential = await navigator.credentials.create({ publicKey });
  if (!credential) throw new Error('No passkey was created.');
  return serializeRegistration(credential as PublicKeyCredential);
}

export async function getPasskey(options: PasskeyCeremonyOptions): Promise<Record<string, unknown>> {
  const serverPublicKey = publicKeyOptions(options);
  const publicKey = {
    ...serverPublicKey,
    challenge: decodeBase64Url(serverPublicKey.challenge as string),
    allowCredentials: decodeDescriptors(serverPublicKey.allowCredentials),
  } as unknown as PublicKeyCredentialRequestOptions;
  const credential = await navigator.credentials.get({ publicKey });
  if (!credential) throw new Error('No passkey was selected.');
  return serializeAssertion(credential as PublicKeyCredential);
}

function serializeRegistration(credential: PublicKeyCredential): Record<string, unknown> {
  const response = credential.response as AuthenticatorAttestationResponse;
  const responseWithTransports = response as AuthenticatorAttestationResponse & { getTransports?: () => AuthenticatorTransport[] };
  const credentialId = encodeBase64Url(credential.rawId);
  return {
    id: credentialId,
    rawId: credentialId,
    type: 'public-key',
    authenticatorAttachment: credential.authenticatorAttachment,
    clientExtensionResults: credential.getClientExtensionResults(),
    response: {
      clientDataJSON: encodeBase64Url(response.clientDataJSON),
      attestationObject: encodeBase64Url(response.attestationObject),
      transports: responseWithTransports.getTransports?.call(response),
    },
  };
}

function serializeAssertion(credential: PublicKeyCredential): Record<string, unknown> {
  const response = credential.response as AuthenticatorAssertionResponse;
  const credentialId = encodeBase64Url(credential.rawId);
  return {
    id: credentialId,
    rawId: credentialId,
    type: 'public-key',
    authenticatorAttachment: credential.authenticatorAttachment,
    clientExtensionResults: credential.getClientExtensionResults(),
    response: {
      clientDataJSON: encodeBase64Url(response.clientDataJSON),
      authenticatorData: encodeBase64Url(response.authenticatorData),
      signature: encodeBase64Url(response.signature),
      userHandle: response.userHandle ? encodeBase64Url(response.userHandle) : null,
    },
  };
}
