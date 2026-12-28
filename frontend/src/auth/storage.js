const TOKEN_KEY = 'ai-chatbot.token';
const USER_KEY = 'ai-chatbot.user';

export const UNAUTHORIZED_EVENT = 'ai-chatbot:unauthorized';

// localStorage can be unavailable (privacy modes, embedded webviews). The
// in-memory fallback keeps the current tab working for the session.
let memoryToken = null;
let memoryUser = null;

export function getToken() {
  try {
    return localStorage.getItem(TOKEN_KEY) ?? memoryToken;
  } catch {
    return memoryToken;
  }
}

export function setToken(token) {
  memoryToken = token;
  try {
    localStorage.setItem(TOKEN_KEY, token);
  } catch {
    // ignore - memory fallback keeps the tab signed in
  }
}

export function getStoredUser() {
  try {
    const raw = localStorage.getItem(USER_KEY);
    if (raw) return JSON.parse(raw);
  } catch {
    // ignore and fall back
  }
  return memoryUser;
}

export function setStoredUser(user) {
  memoryUser = user;
  try {
    localStorage.setItem(USER_KEY, JSON.stringify(user));
  } catch {
    // ignore - memory fallback keeps the tab signed in
  }
}

export function clearAuth() {
  memoryToken = null;
  memoryUser = null;
  try {
    localStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(USER_KEY);
  } catch {
    // ignore
  }
}

export function emitUnauthorized() {
  window.dispatchEvent(new Event(UNAUTHORIZED_EVENT));
}
