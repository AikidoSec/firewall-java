package dev.aikido.agent_api.helpers.extraction;

public final class UrlDecodeBudget {
    private static final int MAX_PASSES = 1_024;
    private static final int MAX_CODE_UNITS = 256 * 1_024;

    private int remainingPasses = MAX_PASSES;
    private int remainingCodeUnits = MAX_CODE_UNITS;

    // Charge before decoding: failed and duplicate passes still cost work, and each pass can add at most one variant.
    synchronized boolean tryReservePass(int codeUnits) {
        if (remainingPasses == 0 || codeUnits > remainingCodeUnits) {
            return false;
        }
        remainingPasses--;
        remainingCodeUnits -= codeUnits;
        return true;
    }
}
