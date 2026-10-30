import { AlertOutlined, AuditOutlined, ControlOutlined, FileSearchOutlined, HomeOutlined, InboxOutlined, MobileOutlined, SearchOutlined } from "@ant-design/icons";
import { ErrorComponent, ThemedLayout, useNotificationProvider } from "@refinedev/antd";
import { Authenticated, Refine } from "@refinedev/core";
import routerProvider, { CatchAllNavigate, DocumentTitleHandler } from "@refinedev/react-router";
import { App as AntApp, ConfigProvider } from "antd";
import { BrowserRouter, Outlet, Route, Routes } from "react-router";
import { authProvider } from "./auth/authProvider";
import { ConsoleHeader } from "./components/header";
import { Approvals } from "./pages/approvals";
import { Callback, Login } from "./pages/auth";
import { Alerts, Controls } from "./pages/controls";
import { Devices } from "./pages/devices";
import { Today } from "./pages/today";
import { EscrowPage } from "./pages/escrow";
import { Escrows } from "./pages/escrows";
import { DepositReview, Disputes, Returns, UnallocatedReceipts, UnknownPayouts } from "./pages/queues";
import { VerifyEt } from "./pages/verify";

/**
 * The menu, grouped as docs/REDESIGN.md (K1) lays it out. Refine resources only name pages here: data goes through the
 * typed admin-api client, not a data provider.
 */
const resources = [
  { name: "today", list: "/", meta: { label: "Today", icon: <HomeOutlined /> } },
  { name: "queues", meta: { label: "Work queues", icon: <InboxOutlined /> } },
  { name: "payouts-unknown", list: "/queues/payouts-unknown", meta: { parent: "queues", label: "Payouts unknown" } },
  { name: "deposit-review", list: "/queues/deposit-review", meta: { parent: "queues", label: "Deposit review" } },
  { name: "disputes", list: "/queues/disputes", meta: { parent: "queues", label: "Disputes" } },
  { name: "unallocated-receipts", list: "/queues/unallocated-receipts", meta: { parent: "queues", label: "Unallocated receipts" } },
  { name: "returns", list: "/queues/returns", meta: { parent: "queues", label: "Returns" } },
  { name: "records", meta: { label: "Records", icon: <FileSearchOutlined /> } },
  { name: "escrows", list: "/escrows", show: "/escrows/:escrowId", meta: { parent: "records", label: "Escrows" } },
  { name: "approvals", list: "/approvals", meta: { parent: "records", label: "Approvals", icon: <AuditOutlined /> } },
  { name: "operations", meta: { label: "Operations", icon: <ControlOutlined /> } },
  { name: "devices", list: "/devices", meta: { parent: "operations", label: "Payment phones", icon: <MobileOutlined /> } },
  { name: "controls", list: "/controls", meta: { parent: "operations", label: "Controls and limits" } },
  { name: "alerts", list: "/alerts", meta: { parent: "operations", label: "Alerts", icon: <AlertOutlined /> } },
  { name: "verify-et", list: "/verify-et", meta: { parent: "operations", label: "Verify.ET lookup", icon: <SearchOutlined /> } },
];

/** The shared look (docs/REDESIGN.md): Escrow green as the only brand color. */
const theme = {
  token: {
    colorPrimary: "#0b6e4f",
    colorLink: "#0b6e4f",
    colorInfo: "#1e56c8",
    colorWarning: "#a2470a",
    colorError: "#a8281c",
    borderRadius: 8,
    fontFamily: "system-ui, -apple-system, 'Segoe UI', Roboto, 'Noto Sans', 'Noto Sans Ethiopic', sans-serif",
  },
};

export function App() {
  return (
    <BrowserRouter>
      <ConfigProvider theme={theme}>
        <AntApp>
          <Refine
            routerProvider={routerProvider}
            authProvider={authProvider}
            notificationProvider={useNotificationProvider}
            resources={resources}
            options={{ syncWithLocation: true, disableTelemetry: true, title: { text: "Escrow operators" } }}
          >
            <Routes>
              <Route
                element={
                  <Authenticated key="console" fallback={<CatchAllNavigate to="/login" />}>
                    <ThemedLayout Header={ConsoleHeader}>
                      <Outlet />
                    </ThemedLayout>
                  </Authenticated>
                }
              >
                <Route index element={<Today />} />
                <Route path="/queues/payouts-unknown" element={<UnknownPayouts />} />
                <Route path="/queues/deposit-review" element={<DepositReview />} />
                <Route path="/queues/disputes" element={<Disputes />} />
                <Route path="/queues/unallocated-receipts" element={<UnallocatedReceipts />} />
                <Route path="/queues/returns" element={<Returns />} />
                <Route path="/escrows" element={<Escrows />} />
                <Route path="/escrows/:escrowId" element={<EscrowPage />} />
                <Route path="/approvals" element={<Approvals />} />
                <Route path="/controls" element={<Controls />} />
                <Route path="/alerts" element={<Alerts />} />
                <Route path="/devices" element={<Devices />} />
                <Route path="/verify-et" element={<VerifyEt />} />
                <Route path="*" element={<ErrorComponent />} />
              </Route>
              <Route path="/login" element={<Login />} />
              <Route path="/callback" element={<Callback />} />
            </Routes>
            <DocumentTitleHandler />
          </Refine>
        </AntApp>
      </ConfigProvider>
    </BrowserRouter>
  );
}
