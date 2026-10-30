import { LogoutOutlined, SafetyCertificateOutlined } from "@ant-design/icons";
import { useGetIdentity, useLogout } from "@refinedev/core";
import { Avatar, Button, Layout, Space, Tag, Typography } from "antd";
import type { OperatorIdentity } from "../auth/authProvider";

/** Which deployment this console belongs to, from its address, so nobody mistakes staging for production. */
export function environment(hostname = window.location.hostname): { label: string; color: string } {
  if (hostname === "localhost" || hostname === "127.0.0.1") return { label: "LOCAL", color: "default" };
  if (hostname.includes("staging")) return { label: "STAGING", color: "gold" };
  return { label: "PRODUCTION", color: "red" };
}

/** The top bar: the environment, and who is signed in, with how. */
export function ConsoleHeader() {
  const { data: operator } = useGetIdentity<OperatorIdentity>();
  const { mutate: logout } = useLogout();
  const env = environment();
  return (
    <Layout.Header
      style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 16, padding: "0 20px", background: "#10251c", height: 56 }}
    >
      <Tag color={env.color} style={{ fontWeight: 700, letterSpacing: "0.04em" }}>
        {env.label}
      </Tag>
      <Space size="middle">
        <Avatar style={{ background: "#2f6b52" }}>{operator?.name.slice(0, 1).toUpperCase()}</Avatar>
        <Space direction="vertical" size={0} style={{ lineHeight: 1.2 }}>
          <Typography.Text strong style={{ color: "#fff" }}>
            {operator?.name ?? "…"}
          </Typography.Text>
          {operator?.mfa && (
            <Typography.Text style={{ color: "#a9bdb2", fontSize: 12 }}>
              <SafetyCertificateOutlined /> Operator · 2-step verified
            </Typography.Text>
          )}
        </Space>
        <Button ghost size="small" icon={<LogoutOutlined />} onClick={() => logout()}>
          Sign out
        </Button>
      </Space>
    </Layout.Header>
  );
}
