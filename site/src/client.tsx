import { createRoot, hydrateRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router'
import { App } from './App'
import './style.css'

const root = document.getElementById('root')!
const app = (
  <BrowserRouter basename={import.meta.env.BASE_URL}>
    <App />
  </BrowserRouter>
)
if (root.firstElementChild) hydrateRoot(root, app)
else createRoot(root).render(app)
