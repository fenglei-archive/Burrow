package org.purplei2p.i2pd.nativelib;

/** i2pd JNI 的致命错误回调。 */
public interface FatalHandler {
    void onFatal(String message);
}
