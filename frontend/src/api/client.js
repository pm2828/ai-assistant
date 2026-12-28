import axios from 'axios';
import { clearAuth, emitUnauthorized, getToken } from '../auth/storage.js';

// Vite inlines VITE_* variables at build time. The fallback keeps local
// development working without a frontend/.env file.
export const API_BASE_URL = (import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');

const client = axios.create({
  baseURL: API_BASE_URL,
  // Sending a message can take a while (provider read timeout 30s + retries).
  timeout: 60000,
  headers: { 'Content-Type': 'application/json' },
});

// On these endpoints a 401 is a normal business answer (bad credentials), not
// an expired session - do not log the user out for it.
const CREDENTIAL_ENDPOINTS = ['/api/auth/login', '/api/auth/register'];

client.interceptors.request.use((config) => {
  const token = getToken();
  if (token) {
    config.headers.Authorization = `Bearer ${token}`;
  }
  return config;
});

client.interceptors.response.use(
  (response) => response,
  (error) => {
    const status = error.response?.status;
    const url = error.config?.url || '';
    const isCredentialEndpoint = CREDENTIAL_ENDPOINTS.some((path) => url.startsWith(path));

    if (status === 401 && !isCredentialEndpoint && getToken()) {
      // Token expired or revoked: drop it once and let AuthContext show the
      // login screen. 503s (backing service down) never land here, so the
      // stored session is kept while MySQL/Redis/OpenAI are unavailable.
      clearAuth();
      emitUnauthorized();
    }
    return Promise.reject(error);
  },
);

export default client;
