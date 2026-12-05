import { createContext, useCallback, useContext, useLayoutEffect, useMemo, useState, type PropsWithChildren } from "react";

export type ThemePreference = "light" | "dark" | "system";
type ThemeContextValue = {
  preference: ThemePreference;
  setPreference: (value: ThemePreference) => void;
  reducedTransparency: boolean;
  setReducedTransparency: (value: boolean) => void;
};

const ThemeContext = createContext<ThemeContextValue | null>(null);
const isPreference = (value: string | null): value is ThemePreference => value === "light" || value === "dark" || value === "system";

function initialPreference(): ThemePreference {
  const fromDocument = document.documentElement.dataset.themePreference;
  if (isPreference(fromDocument ?? null)) return fromDocument as ThemePreference;
  try {
    const stored = localStorage.getItem("latentjam.theme");
    if (isPreference(stored)) return stored;
  } catch { /* Storage may be disabled by the browser. */ }
  return "system";
}

export function ThemeProvider({ children }: PropsWithChildren) {
  const [preference, setPreference] = useState<ThemePreference>(initialPreference);
  const [reducedTransparency, setReducedTransparency] = useState(() => {
    if (document.documentElement.dataset.reducedTransparency === "true") return true;
    try { return localStorage.getItem("latentjam.reduceTransparency") === "true"; }
    catch { return false; }
  });
  const [systemDark, setSystemDark] = useState(() => window.matchMedia("(prefers-color-scheme: dark)").matches);

  useLayoutEffect(() => {
    const media = window.matchMedia("(prefers-color-scheme: dark)");
    const update = () => setSystemDark(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, []);

  const applyTheme = useCallback(() => {
    const dark = preference === "dark" || (preference === "system" && systemDark);
    const root = document.documentElement;
    root.dataset.themePreference = preference;
    root.dataset.theme = dark ? "dark" : "light";
    root.dataset.reducedTransparency = String(reducedTransparency);
    root.style.colorScheme = dark ? "dark" : "light";
    document.querySelector<HTMLMetaElement>('meta[name="theme-color"]')?.setAttribute("content", dark ? "#000000" : "#F2F2F7");
    try {
      localStorage.setItem("latentjam.theme", preference);
      localStorage.setItem("latentjam.reduceTransparency", String(reducedTransparency));
    } catch { /* Theme remains active for this session. */ }
  }, [preference, reducedTransparency, systemDark]);

  useLayoutEffect(applyTheme, [applyTheme]);

  const value = useMemo(() => ({ preference, setPreference, reducedTransparency, setReducedTransparency }), [preference, reducedTransparency]);
  return <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>;
}

export function useTheme() {
  const context = useContext(ThemeContext);
  if (!context) throw new Error("useTheme must be used inside ThemeProvider");
  return context;
}
