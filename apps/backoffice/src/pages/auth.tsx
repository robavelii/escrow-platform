import { useLogin } from "@refinedev/core";
import { Alert, Button, Card, Flex, Typography } from "antd";
import { useEffect, useState } from "react";
import { useNavigate } from "react-router";
import { users } from "../auth/oidc";

export function Login() {
  const { mutate: login, isPending } = useLogin();
  return (
    <Flex align="center" justify="center" style={{ minHeight: "100vh", padding: 16 }}>
      <Card style={{ maxWidth: 380, width: "100%" }}>
        <Typography.Title level={4}>Escrow operator console</Typography.Title>
        <Typography.Paragraph type="secondary">Sign in with your operator account and second factor.</Typography.Paragraph>
        <Button type="primary" block loading={isPending} onClick={() => login({})}>
          Sign in
        </Button>
      </Card>
    </Flex>
  );
}

/** Where Keycloak sends the operator back with the authorization code. */
export function Callback() {
  const navigate = useNavigate();
  const [error, setError] = useState<string>();
  useEffect(() => {
    users
      .signinRedirectCallback()
      .then(() => navigate("/", { replace: true }))
      .catch((e: unknown) => setError(e instanceof Error ? e.message : String(e)));
  }, [navigate]);
  return error ? <Alert type="error" message="Sign-in failed" description={error} style={{ margin: 24 }} /> : null;
}
