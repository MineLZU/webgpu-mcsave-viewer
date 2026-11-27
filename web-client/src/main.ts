import init, { Viewer } from "./wasm/viewer_web.js";
import { fetchVerified } from "./content";
import { Connection } from "./connection";
import { install_fps_counter } from "./fps";

const canvas = document.querySelector<HTMLCanvasElement>("#view")!;
const statusLine = document.querySelector<HTMLDivElement>("#status")!;
const SPEED = 20; // blocks per second; Shift triples it
const LOOK = 0.0025; // radians per pixel of mouse movement

const show = (text: string) => (statusLine.textContent = text);

function fitCanvas(viewer: Viewer | null) {
  const ratio = window.devicePixelRatio || 1;
  const width = Math.max(1, Math.floor(canvas.clientWidth * ratio));
  const height = Math.max(1, Math.floor(canvas.clientHeight * ratio));
  if (canvas.width !== width || canvas.height !== height) {
    canvas.width = width;
    canvas.height = height;
    viewer?.resize(width, height);
  }
}

async function start() {
  if (!("gpu" in navigator)) throw new Error("此浏览器不支持 WebGPU");
  await init();
  fitCanvas(null);
  const viewer = await Viewer.create(canvas);
  window.addEventListener("resize", () => fitCanvas(viewer));

  const connection = new Connection({
    viewer,
    fetchContent: (dictionaryHash, assetsHash) =>
      Promise.all([
        fetchVerified(dictionaryHash),
        fetchVerified(assetsHash, (loaded) => show(`正在下载资源… ${(loaded / 1048576).toFixed(1)} MiB`)),
      ]),
    loadContent: (dictionary, assets) => viewer.load_content(dictionary, assets),
    onFrame: () => viewer.take_outgoing().forEach((bytes) => connection.send(bytes)),
    status: show,
    schedule: (callback, delay) => window.setTimeout(callback, delay),
    cancel: (handle) => window.clearTimeout(handle),
  });
  connection.connect();

  // Click to capture the mouse; WASD/Space/Ctrl move, the mouse turns.
  const held = new Set<string>();
  let turn = { yaw: 0, pitch: 0 };
  canvas.addEventListener("click", () => canvas.requestPointerLock());
  window.addEventListener("keydown", (event) => held.add(event.code));
  window.addEventListener("keyup", (event) => held.delete(event.code));
  window.addEventListener("blur", () => held.clear());
  document.addEventListener("mousemove", (event) => {
    if (document.pointerLockElement !== canvas) return;
    turn.yaw -= event.movementX * LOOK;
    turn.pitch -= event.movementY * LOOK;
  });

  const fps = install_fps_counter();
  let last = performance.now();
  const loop = (now: number) => {
    const step = Math.min(0.1, (now - last) / 1000) * SPEED * (held.has("ShiftLeft") ? 3 : 1);
    last = now;
    const axis = (plus: string, minus: string) => (held.has(plus) ? 1 : 0) - (held.has(minus) ? 1 : 0);
    const crossed = viewer.move_camera(
      axis("KeyW", "KeyS") * step,
      axis("KeyD", "KeyA") * step,
      axis("Space", "ControlLeft") * step,
      turn.yaw,
      turn.pitch,
    );
    turn = { yaw: 0, pitch: 0 };
    if (crossed) connection.subscribe();
    viewer.frame();
    if (connection.subscribed) show(viewer.status());
    fps.frame();
    requestAnimationFrame(loop);
  };
  requestAnimationFrame(loop);
}

start().catch((error) => show(`启动失败：${error instanceof Error ? error.message : error}`));
