
  import { createRoot } from "react-dom/client";
  import App from "./App.tsx";
  import CallPage from "./CallPage.tsx";
  import { consumeAuthHandoff } from "./utils/secureCall";
  import "./index.css";
  import "./styles/convert.css";

  const isCallPage = window.location.pathname === "/call" || window.location.pathname.startsWith("/call/");
  if (!isCallPage) consumeAuthHandoff();
  createRoot(document.getElementById("root")!).render(isCallPage ? <CallPage /> : <App />);
  