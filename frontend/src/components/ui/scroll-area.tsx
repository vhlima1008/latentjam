import * as ScrollAreaPrimitive from "@radix-ui/react-scroll-area";
import { forwardRef, type ComponentPropsWithoutRef, type ElementRef } from "react";

export const ScrollArea = forwardRef<
  ElementRef<typeof ScrollAreaPrimitive.Root>,
  ComponentPropsWithoutRef<typeof ScrollAreaPrimitive.Root> & {
    viewportClassName?: string;
    viewportProps?: ComponentPropsWithoutRef<typeof ScrollAreaPrimitive.Viewport>;
  }
>(({ children, className = "", viewportClassName = "", viewportProps, type = "auto", ...props }, ref) => (
  <ScrollAreaPrimitive.Root ref={ref} className={"scroll-area " + className} type={type} {...props}>
    <ScrollAreaPrimitive.Viewport
      {...viewportProps}
      className={"scroll-area-viewport " + viewportClassName + (viewportProps?.className ? " " + viewportProps.className : "")}
    >
      {children}
    </ScrollAreaPrimitive.Viewport>
    <ScrollAreaPrimitive.Scrollbar className="scroll-area-scrollbar" orientation="vertical">
      <ScrollAreaPrimitive.Thumb className="scroll-area-thumb" />
    </ScrollAreaPrimitive.Scrollbar>
    <ScrollAreaPrimitive.Corner className="scroll-area-corner" />
  </ScrollAreaPrimitive.Root>
));
ScrollArea.displayName = "ScrollArea";
