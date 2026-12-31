package blood;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.jcef.JBCefJSQuery;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

final class PreviewTest {
    static void run(Project project, VirtualFile file) throws Exception {
        String source = Files.readString(file.toNioPath().getParent().getParent().resolve("preview.blood"));
        if (!PreviewBuild.view(source).startsWith("namespace preview\n")) throw new AssertionError("view staging");
        try {
            PreviewBuild.view("namespace custom\n// fn draw() {}\nfn on() {}");
            throw new AssertionError("missing draw accepted");
        } catch (IOException expected) {}
        if (!"1".equals(System.getenv("JB_BLOOD_TEST_PREVIEW"))) return;
        var app = ApplicationManager.getApplication();
        if (app.isHeadlessEnvironment()) throw new AssertionError("Use test-gui.sh to exercise JCEF");
        var assets = PreviewBuild.compile(source, "", false);
        var window = new AtomicReference<Preview.Window>();
        var completed = new CompletableFuture<String>();
        try {
            app.invokeAndWait(() -> {
                if (!(ActionManager.getInstance().getAction("Blood.Preview") instanceof Preview))
                    throw new AssertionError("preview action");
                var view = new Preview.Window(project, file);
                window.set(view);
                var bridge = JBCefJSQuery.create((com.intellij.ui.jcef.JBCefBrowserBase)view.browser);
                Disposer.register(view.getDisposable(), bridge);
                bridge.addHandler(text -> { completed.complete(text); return null; });
                var test = """
                    <script type="module" src="test.js"></script>
                    """;
                var copy = new java.util.HashMap<>(assets);
                copy.put("index.html", (new String(assets.get("index.html")) + test).getBytes());
                String probe = """
                    let pressed = false;
                    const timer = setInterval(() => {
                        const button = document.querySelector('[role=switch]');
                        const error = document.getElementById('error');
                        if (!error.hidden) { finish(error.textContent); return; }
                        if (!button) return;
                        if (!pressed && button.ariaLabel === 'Alerts off') { pressed = true; button.click(); }
                        else if (pressed && button.ariaLabel === 'Alerts on') finish('ok');
                    }, 50);
                    function finish(answer) { clearInterval(timer); %s }
                    """.formatted(bridge.inject("answer"));
                copy.put("test.js", probe.getBytes());
                view.show();
                try { view.load(copy); } catch (IOException e) { throw new AssertionError(e); }
            });
            String observed = completed.get(45, TimeUnit.SECONDS);
            if (!observed.equals("ok")) throw new AssertionError(observed);
            System.out.println("PASS JCEF Blood UI preview compiled to Wasm and changed state on click");
        } finally {
            if (window.get() != null) app.invokeAndWait(window.get()::doCancelAction);
        }
    }
}
