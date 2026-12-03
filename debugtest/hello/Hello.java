public class Hello {
    public static void main(String[] a) {
        String msg = "pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid() + "\n";
        try {
            java.io.FileOutputStream f = new java.io.FileOutputStream("/data/local/tmp/hello.log", true);
            f.write(msg.getBytes("UTF-8"));
            f.close();
        } catch (Throwable t) {
            try {
                java.io.FileOutputStream f2 = new java.io.FileOutputStream("/sdcard/DSHWorkspace/other_space/RecentsGuard/debugtest/hello.txt", true);
                f2.write((msg + "err=" + t + "\n").getBytes("UTF-8"));
                f2.close();
            } catch (Throwable t2) {}
        }
        System.out.print("STDOUT:" + msg);
    }
}
