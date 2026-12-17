export interface ScanOptions {
  /**
   * Regular expression (without slashes) a recognized number must match.
   * Spaces and dashes are removed from the text before matching.
   * @default "\\d{6,}"
   */
  pattern?: string;
  /** Hint above the frame. @default "Наведите камеру на номер" */
  hint?: string;
  /** Gallery button title. @default "Загрузить из галереи" */
  galleryTitle?: string;
}

export interface ScanResult {
  /** Recognized number. */
  value: string;
}

export interface BmNumberScannerPlugin {
  /**
   * Opens the native camera screen and resolves with the recognized number.
   * Rejects with message "cancelled" when the user taps back.
   *
   * On Android it can also reject with an error `code`:
   * - `"permission_denied"` — the camera permission was not granted;
   * - `"camera_error"` — the camera could not be started (message has details);
   * - `"ocr_error"` — text recognition keeps failing on this device.
   */
  scan(options?: ScanOptions): Promise<ScanResult>;
}
