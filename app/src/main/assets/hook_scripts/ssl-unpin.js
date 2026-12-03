// 绕过 Java 层常见证书校验（TrustManager / SSLContext.init）。
// 用途：让 burp / mitmproxy 能抓到目标 App 的 HTTPS 流量。
// 注意：只解决 Java 层；OkHttp 的 CertificatePinner、Native 层的
// SSL_verify_cert 需要另外 hook，这个脚本不负责。
Java.perform(function () {
    var X509TrustManager = Java.use('javax.net.ssl.X509TrustManager');
    var SSLContext = Java.use('javax.net.ssl.SSLContext');

    var TrustAll = Java.registerClass({
        name: 'com.soreverse.hook.TrustAllManager',
        implements: [X509TrustManager],
        methods: {
            checkClientTrusted: function () {},
            checkServerTrusted: function () {},
            getAcceptedIssuers: function () { return []; }
        }
    });

    var managers = [TrustAll.$new()];
    var init = SSLContext.init.overload(
        '[Ljavax.net.ssl.KeyManager;',
        '[Ljavax.net.ssl.TrustManager;',
        'java.security.SecureRandom'
    );
    init.implementation = function (km, tm, sr) {
        init.call(this, km, managers, sr);
        console.log('[ssl-unpin] SSLContext.init patched');
    };

    // OkHttp 3/4 的 CertificatePinner，很多 App 会单独挂一层。
    try {
        var Pinner = Java.use('okhttp3.CertificatePinner');
        Pinner.check.overload('java.lang.String', 'java.util.List').implementation = function (host, peers) {
            console.log('[ssl-unpin] CertificatePinner.check bypassed: ' + host);
        };
    } catch (e) {
        console.log('[ssl-unpin] okhttp3.CertificatePinner not present');
    }
});
