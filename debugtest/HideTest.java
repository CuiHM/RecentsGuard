import android.os.IBinder;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;

public class HideTest {
    static PrintStream log;
    static void p(String s) { log.println(s); log.flush(); }

    public static void main(String[] args) {
        try {
            log = new PrintStream(new FileOutputStream("/data/local/tmp/rgtest.log", true), true);
        } catch (Throwable t) {
            return;
        }
        p("=== start ===");
        int taskId = Integer.parseInt(args[0]);
        boolean exclude = Boolean.parseBoolean(args[1]);
        p("taskId=" + taskId + " exclude=" + exclude);
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "activity_task");
            p("binder=" + b);
            if (b == null) { p("RESULT=NO_BINDER"); return; }
            Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
            Object iatm = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
            p("iatm=" + iatm);
            Method found = null;
            for (Method m : iatm.getClass().getMethods()) {
                if (m.getName().toLowerCase().contains("exclude")) {
                    StringBuilder sb = new StringBuilder();
                    for (Class<?> c : m.getParameterTypes()) sb.append(c.getSimpleName()).append(',');
                    p("candidate: " + m.getName() + " (" + sb + ")");
                    if ("setExcludeFromRecents".equals(m.getName())
                            && m.getParameterTypes().length == 2) found = m;
                }
            }
            if (found == null) { p("RESULT=NOT_FOUND"); return; }
            Object r = found.invoke(iatm, taskId, exclude);
            p("return=" + r);
            p("RESULT=OK");
        } catch (Throwable t) {
            p("RESULT=FAIL " + t);
            Throwable c = t.getCause();
            if (c != null) p("cause=" + c);
        }
    }
}
