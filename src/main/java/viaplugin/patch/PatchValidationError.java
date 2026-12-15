package viaplugin.patch;

/**
 * A validation problem found while loading local patch files or local state.
 * Malformed files never crash {@link PatchManager#load}; they produce these records.
 *
 * @param file    source file name (e.g. {@code broken.json}), or empty for directory-level errors
 * @param patchId patch id if it could be determined, otherwise empty
 * @param message human-readable explanation
 */
public record PatchValidationError(String file, String patchId, String message) {
    public PatchValidationError {
        file = file == null ? "" : file;
        patchId = patchId == null ? "" : patchId;
        message = message == null ? "" : message;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        if (!file.isEmpty()) {
            sb.append(file).append(": ");
        }
        if (!patchId.isEmpty()) {
            sb.append('[').append(patchId).append("] ");
        }
        sb.append(message);
        return sb.toString();
    }
}
