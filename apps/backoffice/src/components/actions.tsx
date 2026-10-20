import { useGetIdentity } from "@refinedev/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { App, Button, Form, Input, Modal } from "antd";
import { type ReactNode, useState } from "react";
import { ApiProblem, api, idempotent, unwrap } from "../api/client";
import type { OperatorIdentity } from "../auth/authProvider";

/** The signed-in operator, as approvals and the audit trail record them. */
export function useOperator(): OperatorIdentity | undefined {
  return useGetIdentity<OperatorIdentity>().data;
}

export function problemText(error: unknown): string {
  if (error instanceof ApiProblem) return `${error.message} (${error.type})`;
  return error instanceof Error ? error.message : String(error);
}

/**
 * Runs an operator action, then refreshes everything shown. Success and the problem detail are shown to the operator;
 * nothing is retried, so one click is one request (and one Idempotency-Key).
 */
export function useAction<T>(run: (values: T) => Promise<unknown>, success: string) {
  const queries = useQueryClient();
  const { message, notification } = App.useApp();
  return useMutation({
    mutationFn: run,
    retry: false,
    onSuccess: async () => {
      message.success(success);
      await queries.invalidateQueries();
    },
    onError: (error) => notification.error({ message: "Not done", description: problemText(error) }),
  });
}

/** Asks a second operator to approve [action]: the request is checked now, carried out on approval. */
export function useRequestApproval(action: string) {
  return useAction(
    ({ payload, reason }: { payload: Record<string, unknown>; reason: string }) =>
      unwrap(api.POST("/admin/v1/approvals", { params: { header: idempotent() }, body: { action, payload, reason } })),
    "Requested. A second operator must approve it.",
  );
}

/**
 * A button that opens a form in a modal and submits it. [children] are the form's fields; the submitted values go to
 * [onSubmit]. The modal stays open on failure so the operator can correct and resubmit.
 */
export function ActionButton<T extends object>(props: {
  label: string;
  title: string;
  description?: ReactNode;
  danger?: boolean;
  disabled?: boolean;
  submitLabel?: string;
  onSubmit: (values: T) => Promise<unknown>;
  children: ReactNode;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<T>();
  const submit = async () => {
    const values = await form.validateFields();
    setBusy(true);
    try {
      await props.onSubmit(values);
      setOpen(false);
      form.resetFields();
    } catch {
      // Shown by the action's onError; keep the modal open.
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <Button size="small" danger={props.danger} disabled={props.disabled} onClick={() => setOpen(true)}>
        {props.label}
      </Button>
      <Modal
        title={props.title}
        open={open}
        onCancel={() => setOpen(false)}
        onOk={submit}
        okText={props.submitLabel ?? props.label}
        okButtonProps={{ danger: props.danger, loading: busy }}
        destroyOnHidden
      >
        {props.description}
        <Form form={form} layout="vertical" preserve={false}>
          {props.children}
        </Form>
      </Modal>
    </>
  );
}

/** The reason every approval request and every one-operator action records. */
export const ReasonField = ({ label = "Reason" }: { label?: string }) => (
  <Form.Item name="reason" label={label} rules={[{ required: true, whitespace: true, message: "A reason is required" }]}>
    <Input.TextArea rows={3} maxLength={2000} />
  </Form.Item>
);
