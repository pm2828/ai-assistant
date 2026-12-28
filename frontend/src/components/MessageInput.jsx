import { useEffect, useRef } from 'react';
import { SendIcon, SpinnerIcon } from './Icons.jsx';

export const MAX_MESSAGE_LENGTH = 4000;

export default function MessageInput({ value, onChange, onSend, sending }) {
  const textareaRef = useRef(null);
  const length = value.length;
  const canSend = value.trim().length > 0 && length <= MAX_MESSAGE_LENGTH && !sending;

  // Auto-grow the textarea up to a fixed maximum height.
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${Math.min(el.scrollHeight, 200)}px`;
  }, [value]);

  const submit = () => {
    if (canSend) onSend();
  };

  const handleKeyDown = (event) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      submit();
    }
  };

  const handleSubmit = (event) => {
    event.preventDefault();
    submit();
  };

  return (
    <form className="composer" onSubmit={handleSubmit}>
      <div className="composer-inner">
        <div className="composer-box">
          <label htmlFor="message-input" className="sr-only">
            Message
          </label>
          <textarea
            id="message-input"
            ref={textareaRef}
            rows={1}
            placeholder={sending ? 'Waiting for the assistant...' : 'Message AI Chatbot...'}
            value={value}
            maxLength={MAX_MESSAGE_LENGTH}
            onChange={(event) => onChange(event.target.value)}
            onKeyDown={handleKeyDown}
            disabled={sending}
          />
          <button
            type="submit"
            className="send-button"
            disabled={!canSend}
            aria-label={sending ? 'Sending message' : 'Send message'}
            title={sending ? 'Sending...' : 'Send (Enter)'}
          >
            {sending ? <SpinnerIcon size={18} /> : <SendIcon size={18} />}
          </button>
        </div>
        <div className="composer-footer">
          <span className="composer-hint">Enter to send · Shift+Enter for a new line</span>
          {length > MAX_MESSAGE_LENGTH - 300 && (
            <span className={`char-count${length >= MAX_MESSAGE_LENGTH ? ' at-limit' : ''}`}>
              {length}/{MAX_MESSAGE_LENGTH}
            </span>
          )}
        </div>
      </div>
    </form>
  );
}
