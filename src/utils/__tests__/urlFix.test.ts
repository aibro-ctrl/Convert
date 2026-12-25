import { describe, expect, it } from 'vitest';
import { rewriteMediaThroughGateway, upgradeInsecureMediaUrl } from '../urlFix';

describe('upgradeInsecureMediaUrl', () => {
  const httpsPage = { protocol: 'https:', hostname: '153.76.208.62', port: '18443' };

  it('moves same-host HTTP media onto the current HTTPS origin', () => {
    expect(upgradeInsecureMediaUrl('http://153.76.208.62:18080/api/v1/media/a/b.jpg?signature=x', httpsPage))
      .toBe('https://153.76.208.62:18443/api/v1/media/a/b.jpg?signature=x');
  });

  it('maps known plaintext dev ports to their HTTPS counterparts', () => {
    expect(upgradeInsecureMediaUrl('http://46.8.103.46:28080/api/v1/media/a/b.png', httpsPage))
      .toBe('https://46.8.103.46:28443/api/v1/media/a/b.png');
  });

  it('leaves relative URLs and HTTP pages untouched', () => {
    expect(upgradeInsecureMediaUrl('/api/v1/media/a/b.jpg', httpsPage)).toBe('/api/v1/media/a/b.jpg');
    expect(upgradeInsecureMediaUrl('http://153.76.208.62:18080/a.jpg', { ...httpsPage, protocol: 'http:' }))
      .toBe('http://153.76.208.62:18080/a.jpg');
  });
});

describe('rewriteMediaThroughGateway', () => {
  const context = {
    apiOrigin: 'https://46.8.103.46:28443',
    homeId: 'home-1',
    homeOrigin: 'https://153.76.208.62:18443',
  };

  it('relays historical home-node media through the active gateway', () => {
    expect(rewriteMediaThroughGateway('https://153.76.208.62:18443/api/v1/media/convert-media/a.jpg?expires=1&signature=x', context))
      .toBe('https://46.8.103.46:28443/api/v1/gateway/home-1/api/v1/media/convert-media/a.jpg?expires=1&signature=x');
  });

  it('keeps already-gateway-prefixed and unrelated media URLs unchanged', () => {
    expect(rewriteMediaThroughGateway('https://46.8.103.46:28443/api/v1/gateway/home-1/api/v1/media/convert-media/a.jpg', context))
      .toBe('https://46.8.103.46:28443/api/v1/gateway/home-1/api/v1/media/convert-media/a.jpg');
    expect(rewriteMediaThroughGateway('https://cdn.example/avatars/a.jpg', context))
      .toBe('https://cdn.example/avatars/a.jpg');
    expect(rewriteMediaThroughGateway('https://153.76.208.62:18443/api/v1/media/a.jpg', null))
      .toBe('https://153.76.208.62:18443/api/v1/media/a.jpg');
  });
});
