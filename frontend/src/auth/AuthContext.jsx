import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import * as authApi from '../api/auth.js';
import { toApiError } from '../utils/errors.js';
import {
  UNAUTHORIZED_EVENT,
  clearAuth,
  getStoredUser,
  getToken,
  setStoredUser,
  setToken,
} from './storage.js';

const AuthContext = createContext(null);

const SESSION_EXPIRED_MESSAGE = 'Your session has expired. Please sign in again.';

/**
 * Session state for the app.
 *
 * status:
 *  - "checking"      a stored token is being verified with GET /api/auth/me
 *  - "authenticated" token + profile are valid
 *  - "anonymous"     no token (show login/register)
 *  - "unreachable"   token exists but the backend cannot be reached (503/network);
 *                    the stored session is kept and the user can retry - only a
 *                    real 401 clears it (Phase 6 error contract).
 */
export function AuthProvider({ children }) {
  const [user, setUser] = useState(() => getStoredUser());
  const [token, setTokenState] = useState(() => getToken());
  const [status, setStatus] = useState(() => (getToken() ? 'checking' : 'anonymous'));
  const [bootstrapError, setBootstrapError] = useState(null);
  const [notice, setNotice] = useState(null);
  const bootstrapRun = useRef(0);

  const applySession = useCallback((auth) => {
    setToken(auth.accessToken);
    setStoredUser(auth.user);
    setTokenState(auth.accessToken);
    setUser(auth.user);
    setStatus('authenticated');
    setBootstrapError(null);
    setNotice(null);
  }, []);

  const logout = useCallback((message = null) => {
    clearAuth();
    setTokenState(null);
    setUser(null);
    setStatus('anonymous');
    setBootstrapError(null);
    if (message) setNotice(message);
  }, []);

  const verifySession = useCallback(async () => {
    if (!getToken()) {
      setUser(null);
      setTokenState(null);
      setStatus('anonymous');
      return;
    }
    const run = ++bootstrapRun.current;
    setStatus('checking');
    setBootstrapError(null);
    try {
      const profile = await authApi.fetchMe();
      if (run !== bootstrapRun.current) return;
      setStoredUser(profile);
      setUser(profile);
      setTokenState(getToken());
      setStatus('authenticated');
    } catch (error) {
      if (run !== bootstrapRun.current) return;
      const apiError = toApiError(error);
      if (apiError.status === 401) {
        logout(SESSION_EXPIRED_MESSAGE);
      } else {
        // Keep the stored token: 503/network failures do not invalidate a session.
        setStatus('unreachable');
        setBootstrapError(apiError.message);
      }
    }
  }, [logout]);

  useEffect(() => {
    if (getToken()) {
      verifySession();
    }

    const onUnauthorized = () => {
      logout(SESSION_EXPIRED_MESSAGE);
    };
    window.addEventListener(UNAUTHORIZED_EVENT, onUnauthorized);
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, onUnauthorized);
  }, [logout, verifySession]);

  const login = useCallback(
    async (credentials) => {
      const auth = await authApi.login(credentials);
      applySession(auth);
      return auth.user;
    },
    [applySession],
  );

  const register = useCallback(
    async (payload) => {
      await authApi.register(payload);
      // Sign in right after registration so the user lands on the dashboard.
      const auth = await authApi.login({ usernameOrEmail: payload.username, password: payload.password });
      applySession(auth);
      return auth.user;
    },
    [applySession],
  );

  const clearNotice = useCallback(() => setNotice(null), []);

  const value = useMemo(
    () => ({
      user,
      token,
      status,
      bootstrapError,
      notice,
      login,
      register,
      logout,
      retryBootstrap: verifySession,
      clearNotice,
    }),
    [user, token, status, bootstrapError, notice, login, register, logout, verifySession, clearNotice],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  const context = useContext(AuthContext);
  if (!context) {
    throw new Error('useAuth must be used inside <AuthProvider>');
  }
  return context;
}
