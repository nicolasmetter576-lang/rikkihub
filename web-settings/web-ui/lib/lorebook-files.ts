/** Read a picked file as JSON; anything else is an error the caller reports. */
export async function readJsonFile(file: File): Promise<unknown> {
  const text = await file.text();
  try {
    return JSON.parse(text);
  } catch {
    throw new Error("Not a JSON file");
  }
}
