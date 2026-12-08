package io.github.libxposed.api;

public abstract class XposedModule extends XposedInterfaceWrapper implements XposedModuleInterface {
    public XposedModule(XposedInterface base, ModuleLoadedParam param) {
        super(base);
    }
}
