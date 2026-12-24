
  import { createRoot } from "react-dom/client";
  import App from "./App.tsx";
  import CallPage from "./CallPage.tsx";
  import "./index.css";
  import "./styles/convert.css";

  const isCallPage = window.location.pathname === "/call" || window.location.pathname.startsWith("/call/");
  createRoot(document.getElementById("root")!).render(isCallPage ? <CallPage /> : <App />);
  