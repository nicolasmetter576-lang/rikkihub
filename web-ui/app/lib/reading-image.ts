import { clamp, drawPaper } from "./reading-paper";
import type { Composition, ReadingStyle } from "./reading-style";

type Photo = ImageBitmap | HTMLImageElement;
type Canvas = HTMLCanvasElement | OffscreenCanvas;
type Size = { width: number; height: number };

// Reject animated files and excessive decode sizes before asking the browser to allocate a bitmap.
function imageHeader(bytes: DataView) {
  const tag = (at: number) => String.fromCharCode(...new Uint8Array(bytes.buffer, at, 4));
  if (bytes.getUint32(0) === 0x89504e47 && bytes.getUint32(4) === 0x0d0a1a0a && tag(12) === "IHDR") {
    for (let i = 8; i + 12 <= bytes.byteLength; i += bytes.getUint32(i) + 12) {
      const type = tag(i + 4);
      if (i + bytes.getUint32(i) + 12 > bytes.byteLength) throw new Error("png");
      if (type === "acTL" || type === "fcTL" || type === "fdAT") throw new Error("animated");
      if (type === "IEND") return { type: "image/png", width: bytes.getUint32(16), height: bytes.getUint32(20) };
    }
  }
  if (bytes.getUint16(0) === 0xffd8) {
    let i = 2;
    while (i < bytes.byteLength && bytes.getUint8(i) === 0xff) {
      while (bytes.getUint8(i) === 0xff) i++;
      const marker = bytes.getUint8(i++);
      if (marker === 0xda || marker === 0xd9) break;
      if (marker >= 0xc0 && marker <= 0xc3) {
        return { type: "image/jpeg", width: bytes.getUint16(i + 5), height: bytes.getUint16(i + 3) };
      }
      const length = bytes.getUint16(i);
      if (length < 2) break;
      i += length;
    }
  }
  if (tag(0) === "RIFF" && tag(8) === "WEBP" && bytes.getUint32(4, true) + 8 === bytes.byteLength) {
    let size: Size | undefined;
    let extended: Size | undefined;
    for (let i = 12; i + 8 <= bytes.byteLength;) {
      const type = tag(i), length = bytes.getUint32(i + 4, true);
      if (i + 8 + length + length % 2 > bytes.byteLength) throw new Error("webp");
      if (type === "ANIM" || type === "ANMF" || (type === "VP8X" && (bytes.getUint8(i + 8) & 2))) {
        throw new Error("animated");
      }
      if (type === "VP8X") {
        extended = {
          width: (bytes.getUint32(i + 12, true) & 0xffffff) + 1,
          height: (bytes.getUint32(i + 14, true) >>> 8) + 1,
        };
      }
      if ((type === "VP8 " || type === "VP8L") && size) throw new Error("animated");
      if (type === "VP8 ") {
        size = { width: bytes.getUint16(i + 14, true) & 16383, height: bytes.getUint16(i + 16, true) & 16383 };
      } else if (type === "VP8L") {
        const bits = bytes.getUint32(i + 9, true);
        size = { width: (bits & 16383) + 1, height: ((bits >> 14) & 16383) + 1 };
      }
      i += 8 + length + length % 2;
    }
    if (size && (!extended || (extended.width === size.width && extended.height === size.height))) {
      return { type: "image/webp", ...size };
    }
  }
  throw new Error("format");
}

function canvas(width: number, height: number): Canvas {
  if (typeof OffscreenCanvas !== "undefined") return new OffscreenCanvas(width, height);
  const element = document.createElement("canvas");
  element.width = width;
  element.height = height;
  return element;
}

function encode(image: Canvas): Promise<Blob> {
  if ("convertToBlob" in image) return image.convertToBlob({ type: "image/webp", quality: 0.92 });
  return new Promise((resolve, reject) => {
    image.toBlob(blob => blob ? resolve(blob) : reject(new Error("encode")), "image/webp", 0.92);
  });
}

async function decode(blob: Blob): Promise<Photo> {
  if (typeof createImageBitmap === "function") return createImageBitmap(blob, { imageOrientation: "from-image" });
  const image = new Image();
  const url = URL.createObjectURL(blob);
  try {
    image.src = url;
    await image.decode();
    return image;
  } finally {
    URL.revokeObjectURL(url);
  }
}

export async function preparePicture(blob: Blob) {
  if (blob.size > 24 * 1024 * 1024) throw new Error("size");
  const { type, width, height } = imageHeader(new DataView(await blob.arrayBuffer()));
  if ((blob.type && blob.type !== type) || !width || !height || width > 16384 || height > 16384 ||
      width * height > 48_000_000) throw new Error("image");
  const photo = await decode(blob);
  try {
    const scale = Math.min(1, 2048 / Math.max(photo.width, photo.height));
    const image = canvas(Math.max(1, Math.round(photo.width * scale)), Math.max(1, Math.round(photo.height * scale)));
    const ctx = image.getContext("2d")!;
    ctx.imageSmoothingQuality = "high";
    ctx.drawImage(photo, 0, 0, image.width, image.height);
    return await encode(image);
  } finally {
    if ("close" in photo) photo.close();
  }
}

function picturePlacement(photo: Size, target: Size, frame: Composition) {
  const { width: w, height: h } = target;
  const factor = frame.fit === "tile" ? Math.min(w, h) * 0.56 / Math.max(photo.width, photo.height)
    : frame.fit === "cover" ? Math.max(w / photo.width, h / photo.height) : Math.min(w / photo.width, h / photo.height);
  const width = photo.width * factor * frame.scale, height = photo.height * factor * frame.scale;
  const align = (size: number, length: number, focus: number) => {
    if (frame.fit === "contain") return (size - length) * (1 - focus);
    const offset = size / 2 - length * focus;
    return frame.fit === "tile" ? offset : clamp(offset, Math.min(0, size - length), Math.max(0, size - length));
  };
  return { x: align(w, width, frame.x), y: align(h, height, frame.y), width, height };
}

function drawPhoto(photo: Photo, target: Size, frame: Composition, ratio: number) {
  const sheet = canvas(target.width, target.height);
  const c = sheet.getContext("2d", { willReadFrequently: true })!;
  const { x, y, width, height } = picturePlacement(photo, target, frame);
  if (frame.fit === "tile") {
    const pattern = c.createPattern(photo, "repeat")!;
    pattern.setTransform(new DOMMatrix().translate(x, y).scale(width / photo.width, height / photo.height));
    c.fillStyle = pattern;
    c.fillRect(0, 0, target.width, target.height);
  } else {
    c.drawImage(photo, x, y, width, height);
  }
  if (frame.blur) {
    const scale = 1 / (1 + frame.blur * ratio * 0.7);
    const down = canvas(Math.max(1, Math.round(target.width * scale)), Math.max(1, Math.round(target.height * scale)));
    const small = down.getContext("2d")!;
    small.imageSmoothingQuality = "high";
    small.drawImage(sheet, 0, 0, down.width, down.height);
    c.clearRect(0, 0, target.width, target.height);
    c.drawImage(down, 0, 0, target.width, target.height);
  }
  return sheet;
}

async function shareCrop(photo: Photo, target: Size, frame: Composition) {
  const { x, y, width, height } = picturePlacement(photo, target, frame);
  const partialTile = frame.fit === "tile" && (width > target.width || height > target.height);
  let image: Canvas;
  if (partialTile) {
    const scale = Math.min(1, 2048 / Math.max(target.width, target.height));
    const size = { width: Math.max(1, Math.floor(target.width * scale)), height: Math.max(1, Math.floor(target.height * scale)) };
    image = drawPhoto(photo, size, { ...frame, blur: 0 }, 1);
  } else if (frame.fit === "cover") {
    // Round inward so that even a high-resolution original cannot reveal an offscreen strip.
    const left = Math.max(0, Math.ceil(-x * photo.width / width));
    const top = Math.max(0, Math.ceil(-y * photo.height / height));
    const right = Math.min(photo.width, Math.floor((target.width - x) * photo.width / width));
    const bottom = Math.min(photo.height, Math.floor((target.height - y) * photo.height / height));
    if (right > left && bottom > top) {
      image = canvas(right - left, bottom - top);
      image.getContext("2d")!.drawImage(photo, -left, -top);
    } else image = drawPhoto(photo, target, { ...frame, blur: 0 }, 1);
  } else {
    image = canvas(photo.width, photo.height);
    image.getContext("2d")!.drawImage(photo, 0, 0);
  }
  const file = await encode(image);
  const encoded = await new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as string);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
  const composition = partialTile || frame.fit === "cover"
    ? { ...frame, x: 0.5, y: 0.5, scale: 1, fit: "cover" as const }
    : frame;
  return { encoded, composition };
}

export type PaperRequest = Size & {
  ratio: number;
  style: ReadingStyle;
  blob?: Blob;
  action: "display" | "compose" | "share";
};

export type PictureCache = {
  id?: string;
  photo?: Photo;
  key?: string;
  pixels?: ImageData;
};

export async function paint(request: PaperRequest, cache: PictureCache) {
  const { style, blob, width, height, ratio, action } = request;
  const frame = style.composition;
  if (style.pictureId !== cache.id) {
    if (cache.photo && "close" in cache.photo) cache.photo.close();
    cache.photo = undefined;
    cache.pixels = undefined;
    cache.key = undefined;
    cache.id = style.pictureId;
  }
  let pixels: ImageData | undefined;
  let placement;
  if (blob && frame) {
    const photo = cache.photo ??= await decode(blob);
    placement = picturePlacement(photo, request, frame);
    const blur = action === "compose" ? 0 : frame.blur;
    const key = [width, height, ratio, frame.fit, frame.scale, frame.x, frame.y, blur].join("/");
    if (cache.key !== key) {
      const sheet = drawPhoto(photo, request, { ...frame, blur }, ratio);
      cache.pixels = sheet.getContext("2d")!.getImageData(0, 0, width, height);
      cache.key = key;
    }
    pixels = cache.pixels;
  }
  if (action === "compose" && pixels) {
    const frame = new ImageData(new Uint8ClampedArray(pixels.data), width, height);
    return { ...drawPaper({ ...style, paper: false }, false), frame, placement, crop: undefined };
  }
  const result = drawPaper(style, false, width, height, ratio, pixels);
  const crop = action === "share" && result.visible ? await shareCrop(cache.photo!, request, frame!) : undefined;
  return { ...result, crop, placement };
}

export type PaintedPaper = Awaited<ReturnType<typeof paint>>;
