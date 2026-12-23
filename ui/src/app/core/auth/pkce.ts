// PKCE (RFC 7636) helpers for the OpenID Connect authorization code flow. Public clients (the UI) cannot keep a secret,
// so the code verifier proves to the token endpoint that the browser redirected here started the login.

/** Base64url without padding, as RFC 7636 requires. */
export function base64UrlEncode(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** A random URL-safe string of the given length (RFC 7636 allows 43 to 128 characters). */
export function randomString(length: number): string {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~';
  const values = crypto.getRandomValues(new Uint8Array(length));
  let result = '';
  for (const value of values) {
    result += alphabet[value % alphabet.length];
  }
  return result;
}

/** The S256 code challenge of a verifier: BASE64URL(SHA256(ascii(verifier))). */
export async function codeChallengeS256(verifier: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
  return base64UrlEncode(new Uint8Array(digest));
}

export interface PkcePair {
  verifier: string;
  challenge: string;
}

/** A fresh verifier and its S256 challenge. */
export async function newPkcePair(): Promise<PkcePair> {
  const verifier = randomString(64);
  return { verifier, challenge: await codeChallengeS256(verifier) };
}
