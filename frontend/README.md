# Frontend (React + Vite)

This folder is intentionally empty in Phase 1.

It will be scaffolded with Vite in **Phase 8 (React Frontend)** using:

```powershell
npm create vite@latest . -- --template react
npm install
npm install axios react-router-dom
```

Planned structure:

```
frontend/
├── .env                  # VITE_API_BASE_URL=http://localhost:8080
├── index.html
├── package.json
├── vite.config.js
└── src/
    ├── main.jsx
    ├── App.jsx
    ├── api/              # Axios instance + JWT interceptor
    ├── pages/            # LoginPage, RegisterPage, ChatPage
    ├── components/       # ChatSidebar, MessageList, MessageInput, ...
    └── styles/           # CSS files
```
