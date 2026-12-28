import client from './client.js';

export async function listChats({ page = 1, size = 20 } = {}) {
  const { data } = await client.get('/api/chats', { params: { page, size } });
  return data; // PageResponse<ChatResponse>
}

export async function createChat(title) {
  const body = title ? { title } : {};
  const { data } = await client.post('/api/chats', body);
  return data; // ChatResponse
}

export async function getChat(chatId) {
  const { data } = await client.get(`/api/chats/${chatId}`);
  return data; // ChatDetailResponse
}

export async function sendMessage(chatId, content, idempotencyKey) {
  const { data } = await client.post(
    `/api/chats/${chatId}/messages`,
    { content },
    { headers: { 'Idempotency-Key': idempotencyKey } },
  );
  return data; // SendMessageResponse { chatId, userMessage, assistantMessage }
}

export async function deleteChat(chatId) {
  await client.delete(`/api/chats/${chatId}`);
}
