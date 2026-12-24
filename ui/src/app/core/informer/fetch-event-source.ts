/** The part of the native EventSource that watches use. */
export interface WatchSource {
  /** 0 connecting, 1 open, 2 closed, as on EventSource. */
  readonly readyState: number;
  onopen: ((event: Event) => void) | null;
  onerror: ((event: Event) => void) | null;
  addEventListener(type: string, listener: (event: Event) => void): void;
  close(): void;
}

const CONNECTING = 0;
const OPEN = 1;
const CLOSED = 2;
const DEFAULT_RETRY_MS = 3000;

/**
 * A server-sent events client on fetch(). The native EventSource cannot send an Authorization header; this one asks
 * for the headers of each connection, so the bearer token travels as on any other API call.
 *
 * Otherwise it behaves like EventSource: a stream that ends or breaks is resumed after the retry delay with
 * Last-Event-ID (readyState 0 during the wait), and a refused request closes the source (readyState 2). Both are
 * reported to onerror.
 */
export class FetchEventSource extends EventTarget implements WatchSource {
  readyState = CONNECTING;
  onopen: ((event: Event) => void) | null = null;
  onerror: ((event: Event) => void) | null = null;

  private readonly abort = new AbortController();
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private retryDelay = DEFAULT_RETRY_MS;
  private lastEventId = '';

  constructor(
    private readonly url: string,
    private readonly headers: () => Record<string, string> = () => ({}),
  ) {
    super();
    void this.connect();
  }

  close(): void {
    this.readyState = CLOSED;
    this.abort.abort();
    if (this.retryTimer !== null) {
      clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
  }

  private async connect(): Promise<void> {
    const headers: Record<string, string> = { ...this.headers(), Accept: 'text/event-stream' };
    if (this.lastEventId !== '') {
      headers['Last-Event-ID'] = this.lastEventId;
    }
    try {
      const response = await fetch(this.url, { headers, cache: 'no-store', signal: this.abort.signal });
      if (this.isClosed()) {
        return;
      }
      const contentType = response.headers.get('Content-Type') ?? '';
      if (response.status !== 200 || !contentType.startsWith('text/event-stream') || response.body === null) {
        this.close();
        this.onerror?.(new Event('error'));
        return;
      }
      this.readyState = OPEN;
      this.onopen?.(new Event('open'));
      await this.read(response.body);
    } catch {
      // A network failure, or close() aborting the request: told apart below.
    }
    if (this.isClosed()) {
      return;
    }
    this.readyState = CONNECTING;
    this.onerror?.(new Event('error'));
    // onerror may have closed the source.
    if (!this.isClosed()) {
      this.retryTimer = setTimeout(() => {
        this.retryTimer = null;
        void this.connect();
      }, this.retryDelay);
    }
  }

  private isClosed(): boolean {
    return this.readyState === CLOSED;
  }

  /** Reads the stream to its end, dispatching one event per blank-line terminated block. */
  private async read(body: ReadableStream<Uint8Array>): Promise<void> {
    const reader = body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let type = '';
    let data: string[] = [];
    let id = this.lastEventId;
    for (;;) {
      const { done, value } = await reader.read();
      if (done || this.isClosed()) {
        // An event without its blank line is incomplete and dropped.
        return;
      }
      buffer += decoder.decode(value, { stream: true });
      // A trailing CR may be the first half of a CRLF: keep it for the next chunk.
      const held = buffer.endsWith('\r') ? '\r' : '';
      const lines = buffer.slice(0, buffer.length - held.length).split(/\r\n|\r|\n/);
      buffer = lines.pop() + held;
      for (const line of lines) {
        if (line === '') {
          this.lastEventId = id;
          if (data.length > 0) {
            this.dispatchEvent(new MessageEvent(type || 'message', { data: data.join('\n'), lastEventId: id }));
            // A listener may have closed the source.
            if (this.isClosed()) {
              return;
            }
          }
          type = '';
          data = [];
          continue;
        }
        const colon = line.indexOf(':');
        const field = colon < 0 ? line : line.slice(0, colon);
        const text = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '');
        if (field === 'event') {
          type = text;
        } else if (field === 'data') {
          data.push(text);
        } else if (field === 'id') {
          id = text;
        } else if (field === 'retry' && /^\d+$/.test(text)) {
          this.retryDelay = Number(text);
        }
        // Anything else, comments (empty field name) included, is ignored.
      }
    }
  }
}
