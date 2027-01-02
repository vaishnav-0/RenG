config.set({
    client: {
        mocha: {
            timeout: 900000,
        },
    },
    browserNoActivityTimeout: 900000,
    // A readback suite can hold the page's only thread for longer than socket.io's default ping window;
    // Karma then drops the browser and silently leaves every later test class unrun.
    pingTimeout: 900000,
    browserDisconnectTimeout: 120000,
    captureTimeout: 120000,
    customLaunchers: {
        ChromeHeadlessNoSandbox: {
            base: "Chrome",
            flags: [
                "--headless=new",
                "--no-sandbox",
                "--enable-gpu",
                "--ignore-gpu-blocklist",
            ],
        },
    },
});
