// Fails when a POST operation does not declare an Idempotency-Key header parameter.
// Opt out with `x-no-idempotency-key: <reason>` on the operation (for example a read-only search).
export default function requireIdempotencyKey(operation) {
  if (operation === null || typeof operation !== 'object') return;
  if (operation['x-no-idempotency-key']) return;

  const parameters = Array.isArray(operation.parameters) ? operation.parameters : [];
  const declared = parameters.some(
    (p) => p && p.in === 'header' && typeof p.name === 'string' && p.name.toLowerCase() === 'idempotency-key',
  );

  if (!declared) {
    return [{ message: 'POST must declare the Idempotency-Key header (or x-no-idempotency-key with a reason).' }];
  }
}
