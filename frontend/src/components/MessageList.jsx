import { useEffect, useRef } from 'react';
import { AlertIcon, ChatIcon, LogoIcon, RefreshIcon, SpinnerIcon } from './Icons.jsx';
import { formatMessageTime, formatTokenTooltip } from '../utils/format.js';

function MessageBubble({ message }) {
  const isUser = message.role === 'USER';
  const time = formatMessageTime(message.createdAt);
  const tokenTooltip = formatTokenTooltip(message);

  return (
    <div className={`message-row ${isUser ? 'message-row-user' : 'message-row-assistant'}`}>
      {!isUser && (
        <span className="message-avatar" aria-hidden="true">
          <LogoIcon size={22} />
        </span>
      )}
      <div className={`message-bubble ${isUser ? 'message-bubble-user' : 'message-bubble-assistant'}`}>
        <p className="message-content">{message.content}</p>
        <div className="message-meta">
          {time && <span>{time}</span>}
          {!isUser && message.totalTokens != null && (
            <span title={tokenTooltip}>{message.totalTokens} tokens</span>
          )}
        </div>
      </div>
    </div>
  );
}

function TypingIndicator() {
  return (
    <div className="message-row message-row-assistant" role="status" aria-live="polite" aria-label="Assistant is typing">
      <span className="message-avatar" aria-hidden="true">
        <LogoIcon size={22} />
      </span>
      <div className="message-bubble message-bubble-assistant typing-bubble">
        <span className="typing-dot" />
        <span className="typing-dot" />
        <span className="typing-dot" />
      </div>
    </div>
  );
}

function PendingExchange({ pending, onRetry, onDismiss }) {
  const failed = pending.status === 'failed';
  const error = pending.error;
  return (
    <>
      <div className="message-row message-row-user">
        <div className={`message-bubble message-bubble-user${failed ? ' message-bubble-failed' : ''}`}>
          <p className="message-content">{pending.content}</p>
          <div className="message-meta">
            <span>{failed ? 'Not sent' : 'Sending...'}</span>
          </div>
        </div>
      </div>

      {pending.status === 'sending' && <TypingIndicator />}

      {failed && (
        <div className="pending-error" role="alert">
          <div className="pending-error-head">
            <AlertIcon size={16} />
            <span>{error?.message || 'The message could not be sent.'}</span>
          </div>
          {error?.retryAfter != null && (
            <span className="pending-error-hint">The server asked to wait {error.retryAfter}s before retrying.</span>
          )}
          <div className="pending-error-actions">
            <button type="button" className="retry-button" onClick={onRetry}>
              <RefreshIcon size={14} /> Retry
            </button>
            <button type="button" className="link-button" onClick={onDismiss}>
              Dismiss
            </button>
          </div>
        </div>
      )}
    </>
  );
}

export default function MessageList({ messages, pending, onRetryPending, onDismissPending }) {
  const scrollRef = useRef(null);
  const bottomRef = useRef(null);

  const count = messages.length;
  const pendingKey = pending ? `${pending.idempotencyKey}:${pending.status}` : 'none';

  // Keep the newest message (or typing indicator) in view.
  useEffect(() => {
    const container = scrollRef.current;
    if (!container) return;
    container.scrollTo({ top: container.scrollHeight, behavior: 'smooth' });
  }, [count, pendingKey]);

  if (count === 0 && !pending) {
    return (
      <div className="message-scroll">
        <div className="empty-conversation">
          <div className="empty-conversation-icon" aria-hidden="true">
            <ChatIcon size={26} />
          </div>
          <h2>This chat is empty</h2>
          <p>Send the first message below and the assistant will reply right here.</p>
        </div>
      </div>
    );
  }

  return (
    <div className="message-scroll" ref={scrollRef}>
      <div className="message-column">
        {messages.map((message) => (
          <MessageBubble key={message.id} message={message} />
        ))}
        {pending && <PendingExchange pending={pending} onRetry={onRetryPending} onDismiss={onDismissPending} />}
        {pending?.status === 'sending' && (
          <span className="sr-only">
            <SpinnerIcon size={1} /> Waiting for the assistant reply
          </span>
        )}
        <div ref={bottomRef} />
      </div>
    </div>
  );
}
