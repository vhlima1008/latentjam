import { forwardRef, type ButtonHTMLAttributes, type ReactNode } from "react";
import { Tooltip, TooltipContent, TooltipTrigger } from "./tooltip";

type IconTooltipButtonProps = ButtonHTMLAttributes<HTMLButtonElement> & {
  label: string;
  children: ReactNode;
};

export const IconTooltipButton = forwardRef<HTMLButtonElement, IconTooltipButtonProps>(
  ({ label, children, className = "icon-button", type = "button", ...props }, ref) => (
    <Tooltip>
      <TooltipTrigger asChild>
        <button ref={ref} {...props} type={type} className={className} aria-label={props["aria-label"] ?? label}>
          {children}
        </button>
      </TooltipTrigger>
      <TooltipContent side="top">{label}</TooltipContent>
    </Tooltip>
  ),
);
IconTooltipButton.displayName = "IconTooltipButton";
