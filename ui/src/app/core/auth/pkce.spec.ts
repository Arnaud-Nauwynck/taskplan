import { base64UrlEncode, codeChallengeS256, newPkcePair, randomString } from './pkce';

describe('PKCE helpers', () => {
  it('encodes base64url without padding or unsafe characters', () => {
    // 0xfb 0xff encodes to "+/8=" in standard base64.
    expect(base64UrlEncode(new Uint8Array([0xfb, 0xff]))).toBe('-_8');
  });

  it('computes the S256 challenge of the RFC 7636 appendix B example', async () => {
    const verifier = 'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk';
    expect(await codeChallengeS256(verifier)).toBe('E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM');
  });

  it('generates verifiers of the requested length from the unreserved alphabet', () => {
    const value = randomString(64);
    expect(value).toHaveLength(64);
    expect(value).toMatch(/^[A-Za-z0-9\-._~]+$/);
  });

  it('pairs a fresh verifier with its challenge', async () => {
    const pair = await newPkcePair();
    expect(pair.verifier.length).toBeGreaterThanOrEqual(43);
    expect(pair.challenge).toBe(await codeChallengeS256(pair.verifier));
    expect((await newPkcePair()).verifier).not.toBe(pair.verifier);
  });
});
