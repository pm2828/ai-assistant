import { useState } from 'react';
import { Link, Navigate, useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext.jsx';
import AuthLayout from '../components/AuthLayout.jsx';
import { AlertIcon, EyeIcon, EyeOffIcon } from '../components/Icons.jsx';
import { toApiError } from '../utils/errors.js';

function redirectTarget(location) {
  const from = location.state?.from;
  if (from?.pathname && from.pathname.startsWith('/') && !['/login', '/register'].includes(from.pathname)) {
    return `${from.pathname}${from.search || ''}`;
  }
  return '/';
}

export default function LoginPage() {
  const { status, login, notice, clearNotice } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();

  const [usernameOrEmail, setUsernameOrEmail] = useState('');
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [errors, setErrors] = useState({});
  const [formError, setFormError] = useState(null);
  const [submitting, setSubmitting] = useState(false);

  if (status === 'authenticated') {
    return <Navigate to="/" replace />;
  }

  const handleSubmit = async (event) => {
    event.preventDefault();
    const nextErrors = {};
    if (!usernameOrEmail.trim()) nextErrors.usernameOrEmail = 'Username or email is required';
    if (!password) nextErrors.password = 'Password is required';
    setErrors(nextErrors);
    setFormError(null);
    if (Object.keys(nextErrors).length > 0) return;

    setSubmitting(true);
    try {
      await login({ usernameOrEmail: usernameOrEmail.trim(), password });
      navigate(redirectTarget(location), { replace: true });
    } catch (error) {
      const apiError = toApiError(error);
      if (apiError.fieldErrors) setErrors(apiError.fieldErrors);
      setFormError(apiError.message);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <AuthLayout title="Welcome back" subtitle="Sign in to continue your conversations.">
      {notice && (
        <div className="banner banner-info auth-banner" role="status">
          <span>{notice}</span>
          <button type="button" className="banner-dismiss" onClick={clearNotice} aria-label="Dismiss notice">
            &times;
          </button>
        </div>
      )}
      {formError && (
        <div className="banner banner-error auth-banner" role="alert">
          <AlertIcon className="banner-icon" />
          <span>{formError}</span>
        </div>
      )}

      <form className="auth-form" onSubmit={handleSubmit} noValidate>
        <div className="field">
          <label htmlFor="login-username">Username or email</label>
          <input
            id="login-username"
            name="usernameOrEmail"
            type="text"
            autoComplete="username"
            autoFocus
            placeholder="alice or alice@example.com"
            value={usernameOrEmail}
            onChange={(event) => setUsernameOrEmail(event.target.value)}
            className={errors.usernameOrEmail ? 'input-invalid' : undefined}
            aria-invalid={Boolean(errors.usernameOrEmail)}
            aria-describedby={errors.usernameOrEmail ? 'login-username-error' : undefined}
          />
          {errors.usernameOrEmail && (
            <p id="login-username-error" className="field-error">
              {errors.usernameOrEmail}
            </p>
          )}
        </div>

        <div className="field">
          <label htmlFor="login-password">Password</label>
          <div className="password-wrap">
            <input
              id="login-password"
              name="password"
              type={showPassword ? 'text' : 'password'}
              autoComplete="current-password"
              placeholder="Your password"
              value={password}
              onChange={(event) => setPassword(event.target.value)}
              className={errors.password ? 'input-invalid' : undefined}
              aria-invalid={Boolean(errors.password)}
              aria-describedby={errors.password ? 'login-password-error' : undefined}
            />
            <button
              type="button"
              className="password-toggle"
              onClick={() => setShowPassword((visible) => !visible)}
              aria-label={showPassword ? 'Hide password' : 'Show password'}
              title={showPassword ? 'Hide password' : 'Show password'}
            >
              {showPassword ? <EyeOffIcon /> : <EyeIcon />}
            </button>
          </div>
          {errors.password && (
            <p id="login-password-error" className="field-error">
              {errors.password}
            </p>
          )}
        </div>

        <button type="submit" className="primary-button auth-submit" disabled={submitting}>
          {submitting ? (
            <>
              <span className="spinner spinner-sm spinner-light" aria-hidden="true" />
              Signing in...
            </>
          ) : (
            'Sign in'
          )}
        </button>
      </form>

      <p className="auth-switch">
        New here? <Link to="/register">Create an account</Link>
      </p>
    </AuthLayout>
  );
}
