import { paint, preparePicture, type PaperRequest, type PictureCache } from "./reading-image";

const cache: PictureCache = {};

self.onmessage = async ({ data }: MessageEvent<PaperRequest | Blob>) => {
  try {
    if (data instanceof Blob) {
      self.postMessage(await preparePicture(data));
    } else {
      const result = await paint(data, cache);
      self.postMessage(result, { transfer: result.frame ? [result.frame.data.buffer] : [] });
    }
  } catch {
    self.postMessage(null);
  }
};
