// Project rules for the escrow API specs (IMPLEMENTATION_PLAN §4.4), run by `redocly lint`.

const MUTATING = new Set(['post', 'put', 'patch', 'delete']);

/** Every mutating operation takes a required `Idempotency-Key` header. */
function IdempotencyKey() {
  return {
    Operation: {
      enter(operation, ctx) {
        const method = String(ctx.key).toLowerCase();
        if (!MUTATING.has(method)) return;
        const pathItem = ctx.parent || {};
        const params = [...(pathItem.parameters || []), ...(operation.parameters || [])].map((p) => ctx.resolve(p).node || {});
        const ok = params.some((p) => p.in === 'header' && String(p.name).toLowerCase() === 'idempotency-key' && p.required === true);
        if (!ok) ctx.report({ message: `${method.toUpperCase()} operations must require an Idempotency-Key header.`, location: ctx.location.key() });
      },
    },
  };
}

/** Errors are RFC 9457 problems: every 4xx and 5xx with a body is application/problem+json, and only that. */
function ProblemErrors() {
  return {
    Responses: {
      enter(responses, ctx) {
        for (const [status, value] of Object.entries(responses)) {
          if (!/^[45]/.test(status)) continue;
          const response = ctx.resolve(value).node || {};
          const types = Object.keys(response.content || {});
          if (types.length === 0) {
            ctx.report({ message: `The ${status} response must have an application/problem+json body.`, location: ctx.location.child([status]).key() });
          } else if (types.some((t) => t !== 'application/problem+json')) {
            ctx.report({ message: `The ${status} response must be application/problem+json only.`, location: ctx.location.child([status]).key() });
          }
        }
      },
    },
  };
}

/** Every request and response body has an example, with synthetic data only. */
function MediaTypeExamples() {
  return {
    MediaType: {
      enter(mediaType, ctx) {
        if (mediaType.example === undefined && mediaType.examples === undefined) {
          ctx.report({ message: 'Every body needs an example (synthetic data only).', location: ctx.location.key() });
        }
      },
    },
  };
}

module.exports = function escrowRules() {
  return {
    id: 'escrow',
    rules: {
      oas3: {
        'idempotency-key': IdempotencyKey,
        'problem-errors': ProblemErrors,
        'media-type-examples': MediaTypeExamples,
      },
    },
  };
};
