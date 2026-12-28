import { WifiOffIcon } from './Icons.jsx';

/**
 * Shown when the user has a stored session but the backend cannot be reached
 * (503 backing-service failure or network error). The token is kept so a retry
 * restores the session without signing in again.
 */
export default function ConnectionScreen({ message, onRetry }) {
  return (
    <div className="status-screen">
      <div className="status-card status-card-wide" role="alert">
        <div className="status-icon status-icon-warning">
          <WifiOffIcon />
        </div>
        <h1>Can&apos;t reach the server</h1>
        <p className="status-text">
          {message || 'The backend is temporarily unavailable.'} Your session is still saved - try again in a moment.
        </p>
        <button type="button" className="primary-button" onClick={onRetry}>
          Try again
        </button>
      </div>
    </div>
  );
}
