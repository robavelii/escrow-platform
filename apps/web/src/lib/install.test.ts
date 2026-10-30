import { act, renderHook } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { useInstall } from "./install";

describe("installing the app", () => {
  it("offers Chrome's prompt once it is handed out, and forgets it after use", async () => {
    const { result } = renderHook(() => useInstall());
    expect(result.current.kind).toBe("unavailable");

    const prompt = vi.fn().mockResolvedValue(undefined);
    const event = Object.assign(new Event("beforeinstallprompt", { cancelable: true }), {
      prompt,
      userChoice: Promise.resolve({ outcome: "accepted" }),
    });
    act(() => void window.dispatchEvent(event));
    expect(event.defaultPrevented).toBe(true);
    expect(result.current.kind).toBe("prompt");

    await act(async () => {
      if (result.current.kind === "prompt") await result.current.install();
    });
    expect(prompt).toHaveBeenCalledOnce();
    expect(result.current.kind).toBe("unavailable");
  });
});
