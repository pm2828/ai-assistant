import { useState } from 'react';
import { Link, Navigate, useNavigate } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext.jsx';
import AuthLayout from '../components/AuthLayout.jsx';
import { AlertIcon, EyeIcon, EyeOffIcon } from '../components/Icons.jsx';
import { toApiError } from '../utils/errors.js';

// Mirrors the Bean Validation rules of RegisterRequest on the backend so most
// mistakes are caught before a round trip; server fieldErrors still win.
function validate(values) {
  const errors = {};
  const username = values.username.trim();
  if (!username) {
    errors.username = 'Username is required';
  } else if (username.length < 3 || username.length > 50) {
    errors.username = 'Username must be 3-50 characters';
  } else if (!/^[a-zA-Z0-9_]+$/.test(username)) {
    errors.username = 'Username may contain only letters, digits and underscore';
  }

  const email = values.email.trim();
  if (!email) {
    errors.email = 'Email is required';
  } else if (email.length > 255 || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    errors.email = 'Email must be a valid email address';
  }

  if (!values.password) {
    errors.password = 'Password is required';
  } else if (values.password.length < 8 || values.password.length > 72) {
    errors.password = 'Password must be 8-72 characters';
  }

  if (!values.confirmPassword) {
    errors.confirmPassword = 'Please confirm your password';
  } else if (values.confirmPassword !== values.password) {
    errors.confirmPassword = 'Passwords do not match';
  }
  return errors;
}

export default function RegisterPage() {
  const { status, register } = useAuth();
  const navigate = useNavigate();

  const [values, setValues] = useState({ username: '', email: '', password: '', confirmPassword: '' });
  const [showPassword, setShowPassword] = useState(false);
  const [errors, setErrors] = useState({});
  const [formError, setFormError] = useState(null);
  const [submitting, setSubmitting] = useState(false);

  if (status === 'authenticated') {
    return <Navigate to="/" replace />;
  }

  const updateField = (field) => (event) => {
    setValues((current) => ({ ...current, [field]: event.target.value }));
    setErrors((current) => (current[field] ? { ...current, [field]: undefined } : current));
  };

  const handleSubmit = async (event) => {
    event.preventDefault();
    setFormError(null);
    const nextErrors = validate(values);
    setErrors(nextErrors);
    if (Object.values(nextErrors).some(Boolean)) return;

    setSubmitting(true);
    try {
      await register({
        username: values.username.trim(),
        email: values.email.trim(),
        password: values.password,
      });
      navigate('/', { replace: true });
    } catch (error) {
      const apiError = toApiError(error);
      if (apiError.fieldErrors) {
        setErrors((current) => ({ ...current, ...apiError.fieldErrors }));
      } else if (apiError.status === 409) {
        // "Username is already taken" / "Email is already registered"
        const lower = apiError.message.toLowerCase();
        if (lower.includes('username')) {
          setErrors((current) => ({ ...current, username: apiError.message }));
        } else if (lower.includes('email')) {
          setErrors((current) => ({ ...current, email: apiError.message }));
        } else {
          setFormError(apiError.message);
        }
      } else {
        setFormError(apiError.message);
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <AuthLayout title="Create your account" subtitle="Start chatting in under a minute - it's free.">
      {formError && (
        <div className="banner banner-error auth-banner" role="alert">
          <AlertIcon className="banner-icon" />
          <span>{formError}</span>
        </div>
      )}

      <form className="auth-form" onSubmit={handleSubmit} noValidate>
        <div className="field">
          <label htmlFor="register-username">Username</label>
          <input
            id="register-username"
            name="username"
            type="text"
            autoComplete="username"
            autoFocus
            placeholder="alice"
            value={values.username}
            onChange={updateField('username')}
            className={errors.username ? 'input-invalid' : undefined}
            aria-invalid={Boolean(errors.username)}
            aria-describedby={errors.username ? 'register-username-error' : 'register-username-hint'}
          />
          {errors.username ? (
            <p id="register-username-error" className="field-error">
              {errors.username}
            </p>
          ) : (
            <p id="register-username-hint" className="field-hint">
              3-50 characters: letters, digits and underscore.
            </p>
          )}
        </div>

        <div className="field">
          <label htmlFor="register-email">Email</label>
          <input
            id="register-email"
            name="email"
            type="email"
            autoComplete="email"
            placeholder="alice@example.com"
            value={values.email}
            onChange={updateField('email')}
            className={errors.email ? 'input-invalid' : undefined}
            aria-invalid={Boolean(errors.email)}
            aria-describedby={errors.email ? 'register-email-error' : undefined}
          />
          {errors.email && (
            <p id="register-email-error" className="field-error">
              {errors.email}
            </p>
          )}
        </div>

        <div className="field">
          <label htmlFor="register-password">Password</label>
          <div className="password-wrap">
            <input
              id="register-password"
              name="password"
              type={showPassword ? 'text' : 'password'}
              autoComplete="new-password"
              placeholder="At least 8 characters"
              value={values.password}
              onChange={updateField('password')}
              className={errors.password ? 'input-invalid' : undefined}
              aria-invalid={Boolean(errors.password)}
              aria-describedby={errors.password ? 'register-password-error' : 'register-password-hint'}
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
          {errors.password ? (
            <p id="register-password-error" className="field-error">
              {errors.password}
            </p>
          ) : (
            <p id="register-password-hint" className="field-hint">
              8-72 characters.
            </p>
          )}
        </div>

        <div className="field">
          <label htmlFor="register-confirm">Confirm password</label>
          <input
            id="register-confirm"
            name="confirmPassword"
            type={showPassword ? 'text' : 'password'}
            autoComplete="new-password"
            placeholder="Repeat your password"
            value={values.confirmPassword}
            onChange={updateField('confirmPassword')}
            className={errors.confirmPassword ? 'input-invalid' : undefined}
            aria-invalid={Boolean(errors.confirmPassword)}
            aria-describedby={errors.confirmPassword ? 'register-confirm-error' : undefined}
          />
          {errors.confirmPassword && (
            <p id="register-confirm-error" className="field-error">
              {errors.confirmPassword}
            </p>
          )}
        </div>

        <button type="submit" className="primary-button auth-submit" disabled={submitting}>
          {submitting ? (
            <>
              <span className="spinner spinner-sm spinner-light" aria-hidden="true" />
              Creating account...
            </>
          ) : (
            'Create account'
          )}
        </button>
      </form>

      <p className="auth-switch">
        Already have an account? <Link to="/login">Sign in</Link>
      </p>
    </AuthLayout>
  );
}
