// Fails when a 4xx, 5xx or default response does not offer application/problem+json.
export default function problemJsonErrors(responses, _options, context) {
  if (responses === null || typeof responses !== 'object') return;

  const results = [];
  for (const [status, response] of Object.entries(responses)) {
    const isError = /^[45]/.test(status) || status === 'default';
    if (!isError) continue;

    const content = response && typeof response === 'object' ? response.content : undefined;
    if (!content || !Object.prototype.hasOwnProperty.call(content, 'application/problem+json')) {
      results.push({
        message: `Response ${status} must use application/problem+json (RFC 9457).`,
        path: [...context.path, status],
      });
    }
  }
  return results;
}
