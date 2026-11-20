// Frames-per-second readout drawn with Minecraft's own bitmap font (the "Mojangles" sheet): the
// browser has no Mojangles font file, so the glyphs come from `font/ascii.png`, like the game does.
import asciiUrl from "../../resources/assets/minecraft/textures/font/ascii.png?url";

const REFRESH_MS = 334;
const CELL = 8; // ascii.png is a 16x16 grid of 8px cell
const FONT_PX = 12; // glyph cell height on screen
const SCALE = FONT_PX / CELL;
const FIRST_CODE = 0x20;
const LAST_CODE = 0x7e;
const SPACE_ADVANCE = 4; // a blank cell scans to width 0; vanilla makes a space a quarter cell wide

export interface FpsCounter {
  /** Count one displayed frame. Redrawing happens at most once per REFRESH_MS. */
  frame(): void;
}

interface Sheet {
  readonly ink: HTMLCanvasElement;
  readonly shadow: HTMLCanvasElement;
  readonly advance: Uint8Array; // per code point, in font pixels
}

function tint(source: HTMLImageElement, color: string): HTMLCanvasElement {
  const canvas = document.createElement("canvas");
  canvas.width = source.width;
  canvas.height = source.height;
  const context = canvas.getContext("2d")!;
  context.drawImage(source, 0, 0);
  context.globalCompositeOperation = "source-in";
  context.fillStyle = color;
  context.fillRect(0, 0, canvas.width, canvas.height);
  return canvas;
}

/** Advances follow `BitmapFont.load`: the rightmost opaque column, rounded up, plus one pixel. */
function measure(sheet: HTMLCanvasElement): Uint8Array {
  const context = sheet.getContext("2d", { willReadFrequently: true })!;
  const { data } = context.getImageData(0, 0, sheet.width, sheet.height);
  const advance = new Uint8Array(LAST_CODE + 1);
  for (let code = FIRST_CODE; code <= LAST_CODE; code++) {
    const originX = (code & 0xf) * CELL;
    const originY = (code >> 4) * CELL;
    let width = 0;
    for (let x = 0; x < CELL; x++) {
      for (let y = 0; y < CELL; y++) {
        if (data[((originY + y) * sheet.width + originX + x) * 4 + 3] !== 0) {
          width = Math.max(width, x + 1);
          break;
        }
      }
    }
    advance[code] = width === 0 ? SPACE_ADVANCE : width + 1;
  }
  return advance;
}

function draw(canvas: HTMLCanvasElement, sheet: Sheet, text: string) {
  let width = 0;
  for (const character of text) width += sheet.advance[character.charCodeAt(0)] ?? SPACE_ADVANCE;
  const ratio = window.devicePixelRatio || 1;
  const pixelWidth = Math.max(1, Math.ceil((width + 1) * SCALE * ratio));
  const pixelHeight = Math.max(1, Math.ceil((FONT_PX + 1) * ratio));
  if (canvas.width !== pixelWidth || canvas.height !== pixelHeight) {
    canvas.width = pixelWidth;
    canvas.height = pixelHeight;
    canvas.style.width = `${(width + 1) * SCALE}px`;
    canvas.style.height = `${FONT_PX + 1}px`;
  }
  const context = canvas.getContext("2d")!;
  context.setTransform(1, 0, 0, 1, 0, 0);
  context.clearRect(0, 0, pixelWidth, pixelHeight);
  context.scale(SCALE * ratio, SCALE * ratio);
  context.imageSmoothingEnabled = false;
  // Vanilla draws every glyph twice: the shadow one pixel down and right, then the ink on top.
  for (const [layer, offset] of [
    [sheet.shadow, 1],
    [sheet.ink, 0],
  ] as const) {
    let pen = 0;
    for (const character of text) {
      const code = character.charCodeAt(0);
      if (code !== 0x20) {
        context.drawImage(layer, (code & 0xf) * CELL, (code >> 4) * CELL, CELL, CELL, pen + offset, offset, CELL, CELL);
      }
      pen += sheet.advance[code] ?? SPACE_ADVANCE;
    }
  }
}

export function install_fps_counter(): FpsCounter {
  const canvas = document.createElement("canvas");
  canvas.id = "fps";
  canvas.setAttribute("aria-hidden", "true"); // decoration: the readout repeats nowhere and means nothing to a screen reader
  document.body.append(canvas);

  let sheet: Sheet | null = null;
  let frames = 0;
  let last = performance.now();
  let fps = 0;
  const redraw = () => {
    if (sheet !== null) draw(canvas, sheet, `${fps} FPS`);
  };

  // A hidden tab stops posting frames; without this the first sample after coming back reads as 1 FPS.
  document.addEventListener("visibilitychange", () => {
    frames = 0;
    last = performance.now();
  });

  const image = new Image();
  image.src = asciiUrl;
  image.addEventListener("load", () => {
    const ink = tint(image, "#ffffff");
    sheet = { ink, shadow: tint(image, "#3f3f3f"), advance: measure(ink) };
    redraw();
  });

  return {
    frame() {
      frames++;
      const now = performance.now();
      if (now - last < REFRESH_MS) return;
      fps = Math.round((frames * 1000) / (now - last));
      frames = 0;
      last = now;
      redraw();
    },
  };
}
