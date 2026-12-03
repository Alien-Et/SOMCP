// 记录 open / openat / fopen 的路径参数。
// 用途：观察 App 在启动、登录、解密阶段读了哪些文件——sandbox 逃逸探测、
// 配置/密钥文件定位、反调试探测（/proc/self/status、/proc/self/maps）。
// 输出量可能很大，建议配合过滤条件使用。
var targets = ['open', 'openat', 'fopen'];

targets.forEach(function (name) {
    var fn = Module.findExportByName(null, name);
    if (fn === null) {
        console.log('[trace-file-open] ' + name + ' not exported');
        return;
    }
    // openat 的路径是 args[1]（dirfd 在 args[0]），open/fopen 是 args[0]。
    var pathIndex = name === 'openat' ? 1 : 0;
    Interceptor.attach(fn, {
        onEnter: function (args) {
            try {
                console.log('[trace-file-open] ' + name + ' ' + args[pathIndex].readCString());
            } catch (e) {
                console.log('[trace-file-open] ' + name + ' <unreadable>');
            }
        }
    });
});
