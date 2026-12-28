import { useCallback, useEffect, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext.jsx';
import * as chatsApi from '../api/chats.js';
import ChatSidebar from '../components/ChatSidebar.jsx';
import MessageList from '../components/MessageList.jsx';
import MessageInput from '../components/MessageInput.jsx';
import { AlertIcon, ChatIcon, MenuIcon, PlusIcon, RefreshIcon, SpinnerIcon } from '../components/Icons.jsx';
import { toApiError } from '../utils/errors.js';
import '../styles/chat.css';

const CHATS_PAGE_SIZE = 20;

function newIdempotencyKey() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `send-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

function parseChatId(param) {
  if (param === undefined) return null;
  const id = Number(param);
  return Number.isInteger(id) && id > 0 ? id : null;
}

export default function ChatPage() {
  const { user, logout } = useAuth();
  const navigate = useNavigate();
  const { chatId: chatIdParam } = useParams();

  const activeChatId = parseChatId(chatIdParam);
  const invalidChatParam = chatIdParam !== undefined && activeChatId === null;

  // Sidebar list state
  const [chats, setChats] = useState([]);
  const [chatsPage, setChatsPage] = useState(1);
  const [chatsHasMore, setChatsHasMore] = useState(false);
  const [chatsLoading, setChatsLoading] = useState(true);
  const [chatsError, setChatsError] = useState(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [creatingChat, setCreatingChat] = useState(false);
  const [deletingChatId, setDeletingChatId] = useState(null);
  const [sidebarError, setSidebarError] = useState(null);
  const [createError, setCreateError] = useState(null); // { message, source: 'sidebar' | 'main' }

  // Active chat state
  const [activeChat, setActiveChat] = useState(null); // ChatDetailResponse
  const [chatLoading, setChatLoading] = useState(false);
  const [chatError, setChatError] = useState(null); // { chatId, message }

  // Composer + optimistic exchange
  const [draft, setDraft] = useState('');
  const [pendingSend, setPendingSend] = useState(null); // { chatId, content, idempotencyKey, status, error? }

  const [sidebarOpen, setSidebarOpen] = useState(false);

  const chatsRequestId = useRef(0);
  const chatRequestId = useRef(0);

  // ---- Data loading -------------------------------------------------------

  const loadChats = useCallback(async ({ page = 1, append = false } = {}) => {
    const requestId = ++chatsRequestId.current;
    if (append) {
      setLoadingMore(true);
    } else {
      setChatsLoading(true);
      setChatsError(null);
    }
    try {
      const data = await chatsApi.listChats({ page, size: CHATS_PAGE_SIZE });
      if (requestId !== chatsRequestId.current) return;
      setChats((current) => {
        if (!append) return data.content;
        const known = new Set(current.map((chat) => chat.id));
        return [...current, ...data.content.filter((chat) => !known.has(chat.id))];
      });
      setChatsPage(data.page);
      setChatsHasMore(!data.last);
    } catch (error) {
      if (requestId !== chatsRequestId.current) return;
      const message = toApiError(error).message;
      if (append) {
        setSidebarError(message);
      } else {
        setChatsError(message);
      }
    } finally {
      if (requestId === chatsRequestId.current) {
        if (append) setLoadingMore(false);
        else setChatsLoading(false);
      }
    }
  }, []);

  const loadChat = useCallback(async (chatId) => {
    const requestId = ++chatRequestId.current;
    setChatLoading(true);
    setChatError(null);
    try {
      const data = await chatsApi.getChat(chatId);
      if (requestId !== chatRequestId.current) return;
      setActiveChat(data);
    } catch (error) {
      if (requestId !== chatRequestId.current) return;
      setActiveChat(null);
      setChatError({ chatId, message: toApiError(error).message });
    } finally {
      if (requestId === chatRequestId.current) setChatLoading(false);
    }
  }, []);

  useEffect(() => {
    loadChats();
  }, [loadChats]);

  useEffect(() => {
    if (invalidChatParam) navigate('/', { replace: true });
  }, [invalidChatParam, navigate]);

  // Reset per-chat state whenever the route chat changes, then load it.
  useEffect(() => {
    chatRequestId.current += 1;
    setActiveChat(null);
    setChatError(null);
    setChatLoading(false);
    setPendingSend(null);
    setDraft('');
    if (activeChatId !== null) {
      loadChat(activeChatId);
    }
  }, [activeChatId, loadChat]);

  // Close the off-canvas sidebar with Escape.
  useEffect(() => {
    if (!sidebarOpen) return undefined;
    const onKeyDown = (event) => {
      if (event.key === 'Escape') setSidebarOpen(false);
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [sidebarOpen]);

  // ---- Sending ------------------------------------------------------------

  const sendContent = useCallback(async (chatId, content, idempotencyKey) => {
    setPendingSend({ chatId, content, idempotencyKey, status: 'sending' });
    try {
      const result = await chatsApi.sendMessage(chatId, content, idempotencyKey);
      setPendingSend((current) => (current && current.idempotencyKey === idempotencyKey ? null : current));

      const received = [result.userMessage, result.assistantMessage].filter(Boolean);
      setActiveChat((current) => {
        if (!current || current.id !== chatId) return current;
        const known = new Set(current.messages.map((message) => message.id));
        const additions = received.filter((message) => !known.has(message.id));
        const latest = received[received.length - 1];
        return {
          ...current,
          messages: [...current.messages, ...additions],
          updatedAt: latest?.createdAt || current.updatedAt,
        };
      });

      const timestamp = received[received.length - 1]?.createdAt;
      setChats((current) => {
        const existing = current.find((chat) => chat.id === chatId);
        if (!existing) return current;
        const updated = timestamp ? { ...existing, updatedAt: timestamp } : existing;
        return [updated, ...current.filter((chat) => chat.id !== chatId)];
      });
    } catch (error) {
      const apiError = toApiError(error);
      setPendingSend((current) =>
        current && current.idempotencyKey === idempotencyKey
          ? { ...current, status: 'failed', error: apiError }
          : current,
      );
    }
  }, []);

  const handleSend = () => {
    const content = draft.trim();
    if (!content || !activeChat || pendingSend?.status === 'sending') return;
    const idempotencyKey = newIdempotencyKey();
    setDraft('');
    sendContent(activeChat.id, content, idempotencyKey);
  };

  // Retry reuses the SAME Idempotency-Key so a request that actually reached the
  // server (e.g. timed out after the reply was saved) is replayed, not duplicated.
  const handleRetrySend = () => {
    if (!pendingSend || pendingSend.status !== 'failed') return;
    sendContent(pendingSend.chatId, pendingSend.content, pendingSend.idempotencyKey);
  };

  const handleDismissFailedSend = () => {
    if (!pendingSend || pendingSend.status !== 'failed') return;
    const { content } = pendingSend;
    setPendingSend(null);
    setDraft((current) => (current.trim() ? current : content));
  };

  // ---- Sidebar actions ----------------------------------------------------

  const handleNewChat = async (source = 'sidebar') => {
    if (creatingChat) return;
    setCreatingChat(true);
    setCreateError(null);
    try {
      const chat = await chatsApi.createChat();
      setChats((current) => (current.some((item) => item.id === chat.id) ? current : [chat, ...current]));
      setSidebarOpen(false);
      navigate(`/chats/${chat.id}`);
    } catch (error) {
      setCreateError({ source, message: toApiError(error).message });
    } finally {
      setCreatingChat(false);
    }
  };

  const handleSelectChat = (chatId) => {
    setSidebarOpen(false);
    if (chatId !== activeChatId) navigate(`/chats/${chatId}`);
  };

  const handleDeleteChat = async (chatId) => {
    if (deletingChatId !== null) return;
    setDeletingChatId(chatId);
    setSidebarError(null);
    try {
      await chatsApi.deleteChat(chatId);
      setChats((current) => current.filter((chat) => chat.id !== chatId));
      if (activeChatId === chatId) navigate('/', { replace: true });
    } catch (error) {
      const apiError = toApiError(error);
      if (apiError.status === 404) {
        // Already gone on the server - drop it locally as well.
        setChats((current) => current.filter((chat) => chat.id !== chatId));
        if (activeChatId === chatId) navigate('/', { replace: true });
      } else {
        setSidebarError(apiError.message);
      }
    } finally {
      setDeletingChatId(null);
    }
  };

  const handleDismissActionError = () => {
    setSidebarError(null);
    setCreateError((current) => (current?.source === 'sidebar' ? null : current));
  };

  const handleLogout = () => {
    logout();
    navigate('/login', { replace: true });
  };

  // ---- Derived render state -----------------------------------------------

  const displayedChat = activeChat && activeChat.id === activeChatId ? activeChat : null;
  const chatFailure = chatError && chatError.chatId === activeChatId ? chatError.message : null;
  const pending = pendingSend && pendingSend.chatId === activeChatId ? pendingSend : null;
  const sending = pending?.status === 'sending';

  const sidebarActionError = sidebarError || (createError?.source === 'sidebar' ? createError.message : null);
  const mainCreateError = createError?.source === 'main' ? createError.message : null;

  let headerTitle = 'New conversation';
  let headerSubtitle = 'Pick a chat from the sidebar or start a new one';
  if (activeChatId !== null) {
    if (displayedChat) {
      const count = displayedChat.messages?.length || 0;
      headerTitle = displayedChat.title;
      headerSubtitle = count === 1 ? '1 message' : `${count} messages`;
    } else if (chatFailure) {
      headerTitle = 'Chat unavailable';
      headerSubtitle = '';
    } else {
      headerTitle = 'Loading chat...';
      headerSubtitle = '';
    }
  }

  useEffect(() => {
    document.title = activeChatId !== null && displayedChat ? `${displayedChat.title} - AI Chatbot` : 'AI Chatbot';
  }, [activeChatId, displayedChat]);

  return (
    <div className="chat-shell">
      <ChatSidebar
        open={sidebarOpen}
        onClose={() => setSidebarOpen(false)}
        chats={chats}
        activeChatId={activeChatId}
        loading={chatsLoading}
        error={chatsError}
        actionError={sidebarActionError}
        onDismissActionError={handleDismissActionError}
        hasMore={chatsHasMore && !chatsError}
        loadingMore={loadingMore}
        creatingChat={creatingChat}
        deletingChatId={deletingChatId}
        sendingChatId={sending ? pending.chatId : null}
        onRetry={() => loadChats()}
        onLoadMore={() => loadChats({ page: chatsPage + 1, append: true })}
        onNewChat={handleNewChat}
        onSelectChat={handleSelectChat}
        onDeleteChat={handleDeleteChat}
        user={user}
        onLogout={handleLogout}
      />

      <main className="chat-main">
        <header className="chat-header">
          <button
            type="button"
            className="icon-button menu-button"
            onClick={() => setSidebarOpen(true)}
            aria-label="Open sidebar"
          >
            <MenuIcon />
          </button>
          <div className="chat-header-text">
            <h1 className="chat-header-title">{headerTitle}</h1>
            {headerSubtitle && <span className="chat-header-subtitle">{headerSubtitle}</span>}
          </div>
        </header>

        <div className="chat-body">
          {activeChatId === null && (
            <div className="empty-state">
              <div className="empty-icon" aria-hidden="true">
                <ChatIcon size={30} />
              </div>
              <h2>What would you like to talk about?</h2>
              <p>
                Start a new chat and send your first message. Every conversation is saved so you can pick it up
                again later.
              </p>
              {mainCreateError && (
                <div className="banner banner-error" role="alert">
                  <AlertIcon size={16} />
                  <span>{mainCreateError}</span>
                </div>
              )}
              <button
                type="button"
                className="primary-button"
                onClick={() => handleNewChat('main')}
                disabled={creatingChat}
              >
                {creatingChat ? <SpinnerIcon size={16} /> : <PlusIcon size={16} />}
                <span>{creatingChat ? 'Creating chat...' : 'Start a new chat'}</span>
              </button>
            </div>
          )}

          {activeChatId !== null && !displayedChat && !chatFailure && (
            <div className="chat-state" role="status" aria-live="polite">
              <span className="spinner spinner-lg" aria-hidden="true" />
              <p className="chat-state-text">Loading chat...</p>
            </div>
          )}

          {activeChatId !== null && !displayedChat && chatFailure && (
            <div className="chat-state" role="alert">
              <div className="status-icon status-icon-warning">
                <AlertIcon size={26} />
              </div>
              <h2>Couldn&apos;t open this chat</h2>
              <p className="chat-state-text">{chatFailure}</p>
              <div className="chat-state-actions">
                <button type="button" className="primary-button" onClick={() => loadChat(activeChatId)}>
                  <RefreshIcon size={15} /> Try again
                </button>
                <button type="button" className="secondary-button" onClick={() => navigate('/')}>
                  Back to start
                </button>
              </div>
            </div>
          )}

          {displayedChat && (
            <>
              <MessageList
                messages={displayedChat.messages || []}
                pending={pending}
                onRetryPending={handleRetrySend}
                onDismissPending={handleDismissFailedSend}
              />
              <MessageInput value={draft} onChange={setDraft} onSend={handleSend} sending={sending} />
            </>
          )}
        </div>
      </main>
    </div>
  );
}
