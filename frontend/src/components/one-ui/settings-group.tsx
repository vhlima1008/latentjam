import type { ReactNode } from "react";

export function SettingsGroup({ title, description, children }: { title: string; description?: string; children: ReactNode }) {
  return (
    <section className="settings-group" aria-labelledby={"settings-" + title.toLowerCase().replace(/[^a-z0-9]+/g, "-")}>
      <header className="settings-group-header">
        <h2 id={"settings-" + title.toLowerCase().replace(/[^a-z0-9]+/g, "-")}>{title}</h2>
        {description && <p>{description}</p>}
      </header>
      <div className="settings-group-items">{children}</div>
    </section>
  );
}

export function SettingsItem({
  title,
  description,
  control,
  className = "",
}: {
  title: string;
  description?: string;
  control: ReactNode;
  className?: string;
}) {
  return (
    <div className={"settings-item " + className}>
      <div className="settings-item-copy">
        <strong>{title}</strong>
        {description && <span>{description}</span>}
      </div>
      <div className="settings-item-control">{control}</div>
    </div>
  );
}
