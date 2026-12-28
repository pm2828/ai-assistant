import { useEffect, useRef, useState } from 'react';
import {
  AlertIcon,
  ChatIcon,
  CloseIcon,
  LogoIcon,
  LogoutIcon,
  PlusIcon,
  RefreshIcon,
  SpinnerIcon,
  TrashIcon,
} from './Icons.jsx';
import { formatChatDate, initials } from '../utils/format.js';

function ChatListItem({ chat, active, deleting, deleteDisabled, onSelect, onDelete }) {
  const [confirming, setConfirming] = useState(false);

  if (confirming) {
    return (
      <div className="chat-item chat-item-confirm" role="listitem">
        <span className="chat-confirm-text">Delete &ldquo;{chat.title}&rdquo;?</span>
        <div className="chat-confirm-actions">
          <button
            type="button"
            className="danger-button"
            onClick={() => {
              setConfirming(false);
              onDelete(chat.id);
            }}
            disabled={deleting}
          >
            {deleting ? 'Deleting...' : 'Delete'}
          </button>
          <button type="button" className="ghost-button" onClick={() => setConfirming(false)} disabled={deleting}>
            Cancel
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className={`chat-item${active ? ' chat-item-active' : ''}`} role="listitem">
      <button
        type="button"
        className="chat-item-main"
        onClick={() => onSelect(chat.id)}
        title={chat.title}
        aria-current={active ? 'page' : undefined}
      >
        <span className="chat-item-title">{chat.title}</span>
        <span className="chat-item-time">{formatChatDate(chat.updatedAt)}</span>
      </button>
      <button
        type="button"
        className="chat-item-delete"
        onClick={() => setConfirming(true)}
        disabled={deleteDisabled || deleting}
        aria-label={`Delete chat ${chat.title}`}
        title="Delete chat"
      >
        <TrashIcon />
      </button>
    </div>
  );
}

function ListSkeleton() {
  return (
    <div className="sidebar-skeleton" aria-hidden="true">
      {[0, 1, 2, 3].map((row) => (
        <div className="skeleton-row" key={row}>
          <span className="skeleton-line skeleton-line-lg" />
          <span className="skeleton-line skeleton-line-sm" />
        </div>
      ))}
    </div>
  );
}

export default function ChatSidebar({
  open,
  onClose,
  chats,
  activeChatId,
  loading,
  error,
  actionError,
  onDismissActionError,
  hasMore,
  loadingMore,
  creatingChat,
  deletingChatId,
  sendingChatId,
  onRetry,
  onLoadMore,
  onNewChat,
  onSelectChat,
  onDeleteChat,
  user,
  onLogout,
}) {
  const asideRef = useRef(null);

  // When the off-canvas sidebar opens, move keyboard focus into it.
  useEffect(() => {
    if (open && asideRef.current) {
      asideRef.current.focus({ preventScroll: true });
    }
  }, [open]);

  return (
    <>
      <div
        className={`sidebar-backdrop${open ? ' sidebar-backdrop-visible' : ''}`}
        onClick={onClose}
        aria-hidden="true"
      />
      <aside
        ref={asideRef}
        tabIndex={-1}
        className={`sidebar${open ? ' sidebar-open' : ''}`}
        aria-label="Chats"
      >
        <div className="sidebar-head">
          <div className="brand">
            <LogoIcon size={28} />
            <span>AI Chatbot</span>
          </div>
          <button type="button" className="icon-button sidebar-close" onClick={onClose} aria-label="Close sidebar">
            <CloseIcon />
          </button>
        </div>

        <button
          type="button"
          className="new-chat-button"
          onClick={() => onNewChat('sidebar')}
          disabled={creatingChat}
        >
          {creatingChat ? <SpinnerIcon size={18} /> : <PlusIcon size={18} />}
          <span>{creatingChat ? 'Creating...' : 'New chat'}</span>
        </button>

        {actionError && (
          <div className="sidebar-alert" role="alert">
            <AlertIcon size={16} />
            <span>{actionError}</span>
            <button type="button" className="sidebar-alert-dismiss" onClick={onDismissActionError} aria-label="Dismiss error">
              <CloseIcon size={14} />
            </button>
          </div>
        )}

        <div className="sidebar-section-label">Recent chats</div>

        <div className="chat-list" role="list">
          {loading && <ListSkeleton />}

          {!loading && error && (
            <div className="sidebar-state">
              <span>Couldn&apos;t load your chats: {error}</span>
              <button type="button" className="retry-button-light" onClick={onRetry}>
                <RefreshIcon size={14} /> Try again
              </button>
            </div>
          )}

          {!loading && !error && chats.length === 0 && (
            <div className="sidebar-state">
              <span>No chats yet. Start a new conversation above.</span>
            </div>
          )}

          {!loading && !error && chats.map((chat) => (
            <ChatListItem
              key={chat.id}
              chat={chat}
              active={chat.id === activeChatId}
              deleting={deletingChatId === chat.id}
              deleteDisabled={deletingChatId !== null || sendingChatId === chat.id}
              onSelect={onSelectChat}
              onDelete={onDeleteChat}
            />
          ))}

          {!loading && !error && hasMore && (
            <button type="button" className="load-more" onClick={onLoadMore} disabled={loadingMore}>
              {loadingMore ? 'Loading...' : 'Load older chats'}
            </button>
          )}
        </div>

        <div className="sidebar-footer">
          <div className="user-chip" title={user?.email || user?.username}>
            <span className="avatar" aria-hidden="true">
              {initials(user?.username)}
            </span>
            <div className="user-chip-text">
              <strong>{user?.username || 'Signed in'}</strong>
              <small>{user?.email}</small>
            </div>
          </div>
          <button type="button" className="icon-button sidebar-logout" onClick={onLogout} aria-label="Sign out" title="Sign out">
            <LogoutIcon />
          </button>
        </div>
      </aside>
    </>
  );
}

/** Small helper for the welcome state button icon. */
export function WelcomeIcon() {
  return <ChatIcon size={30} />;
}
