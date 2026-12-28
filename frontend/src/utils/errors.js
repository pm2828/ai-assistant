/**
 * Normalizes an Axios error into the shape the UI renders. The backend returns
 * the same ErrorResponse JSON for every failure:
 *   { timestamp, status, error, message, path, fieldErrors? }
 */
export function toApiError(error) {
  const response = error?.response;
  const data = response?.data;
  const status = response?.status ?? null;

  if (response) {
    return {
      status,
      message: data?.message || `Request failed (HTTP ${status}). Please try again.`,
      fieldErrors: data?.fieldErrors || null,
      retryAfter: parseRetryAfter(response.headers?.['retry-after']),
    };
  }

  if (error?.code === 'ECONNABORTED') {
    return {
      status: null,
      message: 'The request timed out. The server may be busy - please try again.',
      fieldErrors: null,
      retryAfter: null,
    };
  }

  return {
    status: null,
    message: 'Cannot reach the server. Check your connection and try again.',
    fieldErrors: null,
    retryAfter: null,
  };
}

function parseRetryAfter(headerValue) {
  const seconds = Number(headerValue);
  return Number.isFinite(seconds) && seconds > 0 ? seconds : null;
}
