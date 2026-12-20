/**
 * CI probe (windows-msi job): run with --limit-modules set to exactly
 * the module list found in the installed app's runtime image, so class
 * resolution fails the same way it would inside the packaged runtime.
 *
 * Regression guard for the PR #11 P0: the MSI runtime was missing
 * java.net.http, so HttpsCognitoAuthGateway / HttpPortalApi (created
 * before the main window) threw NoClassDefFoundError on first launch
 * even though install/upgrade/uninstall CI was green. Constructor
 * count forces resolution of constructor signature types without
 * instantiating anything or touching the network.
 */
public final class CheckDesktopModules {
    public static void main(String... args) {
        System.out.println("available=" + ModuleLayer.boot().modules().stream()
                .map(Module::getName).sorted().toList());
        int failed = 0;
        for (String name : new String[] {
                "java.net.http.HttpClient",
                "com.flylink.desktop.account.HttpsCognitoAuthGateway",
                "com.flylink.desktop.account.HttpPortalApi",
                "com.flylink.desktop.account.AccountController",
                "com.flylink.desktop.MainKt",
        }) {
            try {
                Class<?> c = Class.forName(name, false,
                        CheckDesktopModules.class.getClassLoader());
                int ctors = c.getDeclaredConstructors().length;
                System.out.println("OK " + name + " constructors=" + ctors);
            } catch (ClassNotFoundException | LinkageError ex) {
                failed++;
                System.out.println("FAIL " + name + " "
                        + ex.getClass().getSimpleName() + " " + ex.getMessage());
            }
        }
        System.exit(failed > 0 ? 2 : 0);
    }
}
