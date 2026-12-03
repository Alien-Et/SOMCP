// 记录所有 dlopen 调用：谁在运行时加载了哪个 .so。
// 用途：定位动态加载的壳、加固库、插件化模块，以及 dlopen 后再 dlsym
// 的反调试/反注入逻辑。
var dlopen = Module.findExportByName(null, 'dlopen');
var androidDlopen = Module.findExportByName(null, 'android_dlopen_ext');

function hookOpen(label, fn) {
    if (fn === null) {
        console.log('[trace-dlopen] ' + label + ' not exported');
        return;
    }
    Interceptor.attach(fn, {
        onEnter: function (args) {
            try {
                this.path = args[0].readCString();
            } catch (e) {
                this.path = '<unreadable>';
            }
        },
        onLeave: function (retval) {
            console.log('[trace-dlopen] ' + label + '(' + this.path + ') -> ' + retval);
        }
    });
}

hookOpen('dlopen', dlopen);
hookOpen('android_dlopen_ext', androidDlopen);
