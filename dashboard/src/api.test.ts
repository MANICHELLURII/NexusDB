import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, bytes, headTag, listPath, post, request } from './api';

afterEach(() => vi.unstubAllGlobals());

describe('dashboard API contract', () => {
  it('encodes search with the requested page and uses strong head tags', () => {
    expect(listPath(2, 'release_1')).toBe('/api/v1/objects?page=2&size=10&q=release_1');
    expect(headTag(null)).toBe('"empty"');
    expect(headTag('abcd')).toBe('"abcd"');
  });

  it('adds bearer and conditional headers without following a redirect', async () => {
    const fetch = vi.fn().mockResolvedValue(new Response('{}', { status: 201 }));
    vi.stubGlobal('fetch', fetch);
    await request('/api/v1/objects/id/rollback', 'example-token', post({ versionId: 'old' }, { 'If-Match': headTag('head') }));
    const options = fetch.mock.calls[0][1] as RequestInit;
    expect((options.headers as Headers).get('authorization')).toBe('Bearer example-token');
    expect((options.headers as Headers).get('if-match')).toBe('"head"');
    expect(options.redirect).toBe('error');
    expect(options.cache).toBe('no-store');
  });

  it('surfaces stale writes and forbidden operator endpoints', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(new Response('{}', { status: 412 }))
      .mockResolvedValueOnce(new Response(null, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    await expect(request('/api/v1/objects/id/versions', 'token')).rejects.toThrow('The head changed');
    await expect(request('/actuator/metrics', 'token')).rejects.toMatchObject({ status: 403 });
    expect(new ApiError(403, 'Forbidden').message).toBe('Forbidden');
  });

  it('keeps zero and binary units distinct', () => {
    expect(bytes(0)).toBe('0 B');
    expect(bytes(1048576)).toBe('1 MiB');
  });
});
