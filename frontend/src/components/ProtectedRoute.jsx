import { Navigate, useLocation } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext.jsx';
import ConnectionScreen from './ConnectionScreen.jsx';
import LoadingScreen from './LoadingScreen.jsx';

export default function ProtectedRoute({ children }) {
  const { status, bootstrapError, retryBootstrap } = useAuth();
  const location = useLocation();

  if (status === 'checking') {
    return <LoadingScreen label="Checking your session..." />;
  }
  if (status === 'unreachable') {
    return <ConnectionScreen message={bootstrapError} onRetry={retryBootstrap} />;
  }
  if (status !== 'authenticated') {
    return <Navigate to="/login" replace state={{ from: location }} />;
  }
  return children;
}
