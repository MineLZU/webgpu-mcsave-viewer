// The gateway connection: one WebSocket per session, reconnecting on its own and reloading content
// whenever a new session starts with a different dictionary.
//
// A session ends for reasons the browser cannot prevent: the capture mod reconnects, the gateway restarts,
// a slow reader is dropped. Every one of them is answered the same way - open a new socket, take the new
// Hello, fetch whatever that Hello names, subscribe again - so the page never needs a manual reload.

const RECONNECT_MIN_MS = 500;
const RECONNECT_MAX_MS = 8000;

/** How many content downloads may fail in a row before the page stops trying and says why. */
const CONTENT_ATTEMPTS = 5;

export interface ConnectionOptions {
  viewer: {
    handle_frame: (frame: Uint8Array) => string;
    subscribe: () => Uint8Array;
    dictionary_hash: () => string | undefined;
    assets_hash: () => string | undefined;
  };
  fetchContent: (dictionaryHash: string, assetsHash: string) => Promise<[Uint8Array, Uint8Array]>;
  loadContent: (dictionary: Uint8Array, assets: Uint8Array) => void;
  onFrame: () => void;
  status: (text: string) => void;
  schedule: (callback: () => void, delay: number) => number;
  cancel: (handle: number) => void;
}

/**
 * Opens sessions until one stays up, and drives the content load each new session needs.
 *
 * A frame is only applied while its own socket is still the live one: a message already in flight when the
 * connection dropped belongs to the session that just ended, and applying it would mix two revisions.
 */
export class Connection {
  private socket: WebSocket | null = null;
  private ready = false;
  private retry: number | null = null;
  private delay = RECONNECT_MIN_MS;
  private contentFailures = 0;
  /** Set once a content download is hopeless, so a broken release does not spin forever. */
  private givenUp = false;

  constructor(private readonly options: ConnectionOptions) {}

  /** Whether the current session has its content loaded and may move the camera and resubscribe. */
  get subscribed(): boolean {
    return this.ready;
  }

  connect() {
    if (this.givenUp) return;
    const { status } = this.options;
    status("正在连接网关…");
    const socket = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/viewer`);
    socket.binaryType = "arraybuffer";
    this.socket = socket;
    const live = () => this.socket === socket;

    socket.onopen = () => {
      if (!live()) return;
      this.delay = RECONNECT_MIN_MS;
    };
    socket.onmessage = (event) => {
      if (!live()) return;
      void this.receive(event.data as ArrayBuffer);
    };
    socket.onerror = () => {
      // `onclose` follows every error that matters; closing here keeps a half-open socket from lingering.
      if (live()) socket.close();
    };
    socket.onclose = (event) => {
      if (!live()) return;
      this.socket = null;
      this.ready = false;
      if (this.givenUp) return;
      const wait = this.nextDelay();
      status(`连接已断开（${event.code}${event.reason ? `：${event.reason}` : ""}），${wait} 毫秒后重连…`);
      if (this.retry !== null) this.options.cancel(this.retry);
      this.retry = this.options.schedule(() => {
        this.retry = null;
        this.connect();
      }, wait);
    };
  }

  /** Subscribes the current session to the camera's view; a no-op before the content is loaded. */
  subscribe(): boolean {
    if (!this.ready || this.socket === null || this.socket.readyState !== WebSocket.OPEN) return false;
    this.socket.send(this.options.viewer.subscribe());
    return true;
  }

  /** Sends a frame the wasm side queued, such as a resync request; dropped when no session is open. */
  send(bytes: Uint8Array) {
    if (this.socket !== null && this.socket.readyState === WebSocket.OPEN) this.socket.send(bytes);
  }

  private async receive(data: ArrayBuffer) {
    const { viewer, onFrame, status } = this.options;
    const socket = this.socket;
    let result: string;
    try {
      result = viewer.handle_frame(new Uint8Array(data));
    } catch (error) {
      status(`协议错误：${error}`);
      socket?.close(1002, "protocol error");
      return;
    }
    onFrame();
    if (result !== "session") return;

    // The new Hello drops every held Section, so nothing may be moved or resubscribed until it is loaded.
    this.ready = false;
    const dictionaryHash = viewer.dictionary_hash();
    const assetsHash = viewer.assets_hash();
    if (dictionaryHash === undefined || assetsHash === undefined) {
      status("协议错误：会话没有字典与资源哈希");
      socket?.close(1002, "protocol error");
      return;
    }
    status("正在下载字典与资源…");
    let content: [Uint8Array, Uint8Array];
    try {
      content = await this.options.fetchContent(dictionaryHash, assetsHash);
    } catch (error) {
      if (this.socket !== socket) return;
      this.contentFailures += 1;
      if (this.contentFailures >= CONTENT_ATTEMPTS) {
        this.givenUp = true;
        status(`资源加载失败（已重试 ${CONTENT_ATTEMPTS} 次，停止重连）：${message(error)}`);
        socket?.close(1000, "content unavailable");
        return;
      }
      status(`资源加载失败，重试中：${message(error)}`);
      socket?.close(1000, "content unavailable");
      return;
    }
    if (this.socket !== socket) return;
    try {
      status("正在烘焙方块模型…");
      this.options.loadContent(content[0], content[1]);
    } catch (error) {
      if (this.socket !== socket) return;
      status(`资源无法使用：${message(error)}`);
      socket?.close(1002, "content unusable");
      return;
    }
    this.contentFailures = 0;
    this.ready = true;
    this.subscribe();
  }

  /** Exponential backoff, so a gateway that is down is not hammered and a brief drop is barely noticed. */
  private nextDelay(): number {
    const delay = this.delay;
    this.delay = Math.min(RECONNECT_MAX_MS, this.delay * 2);
    return delay;
  }
}

const message = (error: unknown) => (error instanceof Error ? error.message : String(error));
