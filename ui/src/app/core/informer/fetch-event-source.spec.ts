import { FetchEventSource } from './fetch-event-source';

/** A text/event-stream response that sends the given chunks and ends. */
function stream(...chunks: string[]): Response {
  const encoder = new TextEncoder();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(encoder.encode(chunk)));
      controller.close();
    },
  });
  return new Response(body, { headers: { 'Content-Type': 'text/event-stream' } });
}

describe('FetchEventSource', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.useFakeTimers();
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.useRealTimers();
  });

  function headersOfCall(index: number): Record<string, string> {
    return fetchMock.mock.calls[index][1]?.headers as Record<string, string>;
  }

  function collect(source: FetchEventSource, type: string): string[] {
    const received: string[] = [];
    source.addEventListener(type, (event) => received.push((event as MessageEvent<string>).data));
    return received;
  }

  it('sends the headers and parses events split across chunks, ignoring comments', async () => {
    fetchMock.mockResolvedValueOnce(stream(': ping\r\n\r\neve', 'nt: ADDED\r', '\nid: 7\ndata: {"a":\ndata: 1}\n', '\ndata: cut'));
    const source = new FetchEventSource('/api/v1/x', () => ({ Authorization: 'Bearer t' }));
    const added = collect(source, 'ADDED');
    const messages = collect(source, 'message');
    await vi.advanceTimersByTimeAsync(0);

    expect(headersOfCall(0)).toEqual({ Authorization: 'Bearer t', Accept: 'text/event-stream' });
    expect(added).toEqual(['{"a":\n1}']);
    expect(messages).toEqual([]);
    source.close();
  });

  it('resumes an ended stream with Last-Event-ID after the retry delay, with fresh headers', async () => {
    let token = 'first';
    fetchMock.mockResolvedValueOnce(stream('retry: 50\nid: 9\nevent: ADDED\ndata: x\n\n'));
    fetchMock.mockRejectedValueOnce(new TypeError('network'));
    fetchMock.mockResolvedValueOnce(stream());
    const source = new FetchEventSource('/api/v1/x', () => ({ Authorization: token }));
    const states: number[] = [];
    source.onerror = () => states.push(source.readyState);
    await vi.advanceTimersByTimeAsync(0);
    expect(states).toEqual([0]);

    token = 'second';
    await vi.advanceTimersByTimeAsync(50);
    expect(headersOfCall(1)).toEqual({ Authorization: 'second', Accept: 'text/event-stream', 'Last-Event-ID': '9' });
    await vi.advanceTimersByTimeAsync(50);
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(states).toEqual([0, 0, 0]);
    source.close();
  });

  it('closes on a refused request and does not retry', async () => {
    fetchMock.mockResolvedValueOnce(new Response('{}', { status: 401 }));
    const source = new FetchEventSource('/api/v1/x');
    const onerror = vi.fn();
    source.onerror = onerror;
    await vi.advanceTimersByTimeAsync(10_000);

    expect(source.readyState).toBe(2);
    expect(onerror).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('stops dispatching and retrying once closed', async () => {
    fetchMock.mockResolvedValueOnce(stream('event: ADDED\ndata: 1\n\nevent: ADDED\ndata: 2\n\n'));
    const source = new FetchEventSource('/api/v1/x');
    const onerror = vi.fn();
    source.onerror = onerror;
    const added = collect(source, 'ADDED');
    source.addEventListener('ADDED', () => source.close());
    await vi.advanceTimersByTimeAsync(10_000);

    expect(added).toEqual(['1']);
    expect(onerror).not.toHaveBeenCalled();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls[0][1]?.signal?.aborted).toBe(true);
  });
});
