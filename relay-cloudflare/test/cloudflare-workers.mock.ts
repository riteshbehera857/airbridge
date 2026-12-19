/**
 * Node-side stand-in for the `cloudflare:workers` runtime module. Only the
 * pieces the relay uses are provided.
 */
export class DurableObject<Env = unknown> {
  protected ctx: unknown;
  protected env: Env;

  constructor(ctx: unknown, env: Env) {
    this.ctx = ctx;
    this.env = env;
  }
}
