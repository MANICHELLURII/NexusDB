export const objectsPath = '/api/v1/objects';
export type Page<T> = { items: T[]; page: number; size: number; hasMore: boolean };
export type StoredObject = { id: string; name: string; headVersionId: string | null; createdAt: string };
export type Version = {
  id: string; parentId: string | null; generation: number; createdAt: string;
  message: string | null; filename: string; size: number; sha256: string;
};
export type Diff = { added: number; removed: number; reused: number; changed: number;
  positions: { index: number; kind: string }[] };
export type Session = { username: string; token: string; expiresAt: number };

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(status === 412 ? 'The head changed. Reload its current state before retrying.' : message);
  }
}

export async function request(path: string, token?: string, options: RequestInit = {}) {
  const headers = new Headers(options.headers);
  if (token) headers.set('Authorization', 'Bearer ' + token);
  const response = await fetch(path, { ...options, headers, cache: 'no-store', redirect: 'error' });
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new ApiError(response.status, problem?.detail ?? `Request failed (HTTP ${response.status}).`);
  }
  return response;
}

export async function json<T>(path: string, token?: string, options?: RequestInit): Promise<T> {
  return (await request(path, token, options)).json();
}

export function post(body: unknown, headers?: Record<string, string>): RequestInit {
  return { method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) };
}

export function listPath(page: number, query: string) {
  return `${objectsPath}?${new URLSearchParams({ page: String(page), size: '10', q: query })}`;
}

export function headTag(head: string | null) {
  return `"${head ?? 'empty'}"`;
}

export function bytes(value: number) {
  if (value < 1024) return `${value.toLocaleString()} B`;
  const units = ['KiB', 'MiB', 'GiB', 'TiB', 'PiB'];
  let scaled = value / 1024;
  let index = 0;
  while (scaled >= 1024 && index < units.length - 1) { scaled /= 1024; index++; }
  return `${scaled.toLocaleString(undefined, { maximumFractionDigits: 1 })} ${units[index]}`;
}

export const time = (date: string) => new Date(date).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
export const errorText = (error: unknown) => error instanceof Error ? error.message : 'The request could not be completed.';
