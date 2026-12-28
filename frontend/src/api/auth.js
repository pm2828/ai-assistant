import client from './client.js';

export async function register({ username, email, password }) {
  const { data } = await client.post('/api/auth/register', { username, email, password });
  return data; // UserResponse
}

export async function login({ usernameOrEmail, password }) {
  const { data } = await client.post('/api/auth/login', { usernameOrEmail, password });
  return data; // AuthResponse { accessToken, tokenType, expiresIn, user }
}

export async function fetchMe() {
  const { data } = await client.get('/api/auth/me');
  return data; // UserResponse
}
