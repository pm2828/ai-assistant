import { BoltIcon, HistoryIcon, LogoIcon, ShieldIcon } from './Icons.jsx';
import '../styles/auth.css';

export default function AuthLayout({ title, subtitle, children }) {
  return (
    <div className="auth-page">
      <aside className="auth-brand">
        <div className="brand-mark">
          <LogoIcon size={30} />
          <span>AI Chatbot</span>
        </div>
        <div className="auth-brand-copy">
          <h2>Conversations that feel effortless.</h2>
          <p>Powered by the OpenAI Responses API, secured with JWT and built on Spring Boot.</p>
          <ul className="auth-features">
            <li>
              <ShieldIcon />
              <span>
                <strong>Secure by design</strong> - JWT sessions, BCrypt password hashing and per-user data isolation.
              </span>
            </li>
            <li>
              <HistoryIcon />
              <span>
                <strong>Every conversation saved</strong> - chat history and token usage stored in MySQL.
              </span>
            </li>
            <li>
              <BoltIcon />
              <span>
                <strong>Resilient chat</strong> - retries, idempotent sends and clear errors when the provider is
                unavailable.
              </span>
            </li>
          </ul>
        </div>
        <p className="auth-brand-foot">Spring Boot 3.5 · React 19 · Vite · MySQL · Redis</p>
      </aside>
      <main className="auth-panel">
        <div className="auth-card">
          <h1>{title}</h1>
          <p className="auth-subtitle">{subtitle}</p>
          {children}
        </div>
      </main>
    </div>
  );
}
