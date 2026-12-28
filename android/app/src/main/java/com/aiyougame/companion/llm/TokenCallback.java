package com.aiyougame.companion.llm;

/**
 * Receives decoded tokens from a native worker.
 * A fresh receiver is used for each generation, including multi-modal requests.
 */
public interface TokenCallback {
    void onToken(String token);
    void onDone(String fullText);
    void onError(String error);
}
