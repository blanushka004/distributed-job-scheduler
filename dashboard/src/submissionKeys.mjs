// Keep the key until the API acknowledges the submission. The server may have
// accepted it even if the browser never received the response.
export function submissionHeaders(keys, path, body = '') {
  const previous = keys.get(path);
  if (previous?.body === body) {
    return { 'Idempotency-Key': previous.key };
  }
  const key = crypto.randomUUID();
  keys.set(path, { body, key });
  return { 'Idempotency-Key': key };
}
