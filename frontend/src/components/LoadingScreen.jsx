export default function LoadingScreen({ label = 'Loading...' }) {
  return (
    <div className="status-screen" role="status" aria-live="polite">
      <div className="status-card">
        <span className="spinner spinner-lg" aria-hidden="true" />
        <p className="status-text">{label}</p>
      </div>
    </div>
  );
}
