import { app, BrowserWindow, Menu, Notification, Tray, shell, nativeImage } from 'electron';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { startServer } from '../server.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const APP_ROOT = path.resolve(__dirname, '..');

let mainWindow = null;
let serverInstance = null;
let tray = null;
let isQuitting = false;

function fileExists(p) {
  try {
    return fs.existsSync(p);
  } catch {
    return false;
  }
}

/**
 * Resolves data directory so:
 * 1) Explicit LUMEN_DATA_DIR env wins.
 * 2) When launched inside lumen-chat (dev, dist/, or dist/win-unpacked/), shares lumen-chat/data with the web version.
 * 3) If a portable `data` folder exists beside the .exe, uses that.
 * 4) Otherwise uses %APPDATA%\LumenChat\data so moving the standalone .exe anywhere works cleanly.
 */
function resolveDataDir() {
  if (process.env.LOCALAI_DATA_DIR || process.env.LUMEN_DATA_DIR) {
    return path.resolve(process.env.LOCALAI_DATA_DIR || process.env.LUMEN_DATA_DIR);
  }

  const exeDir = process.env.PORTABLE_EXECUTABLE_DIR
    ? path.resolve(process.env.PORTABLE_EXECUTABLE_DIR)
    : app.isPackaged
      ? path.dirname(process.execPath)
      : APP_ROOT;

  const candidates = [
    path.join(exeDir, 'data'),
    path.resolve(exeDir, '..', 'data'),
    path.resolve(exeDir, '..', '..', 'data'),
  ];

  for (const dir of candidates) {
    if (fileExists(path.join(dir, 'config.json'))) {
      return dir;
    }
  }

  if (!app.isPackaged) {
    return path.join(APP_ROOT, 'data');
  }

  return path.join(app.getPath('userData'), 'data');
}

function getWindowStatePath(dataDir) {
  return path.join(dataDir, 'window-state.json');
}

function loadWindowState(dataDir) {
  const fallback = { width: 1320, height: 860, maximized: false };
  try {
    const raw = fs.readFileSync(getWindowStatePath(dataDir), 'utf8');
    const parsed = JSON.parse(raw);
    return {
      width: Math.max(880, Number(parsed.width) || fallback.width),
      height: Math.max(580, Number(parsed.height) || fallback.height),
      x: typeof parsed.x === 'number' ? parsed.x : undefined,
      y: typeof parsed.y === 'number' ? parsed.y : undefined,
      maximized: Boolean(parsed.maximized),
    };
  } catch {
    return fallback;
  }
}

function saveWindowState(dataDir, win) {
  if (!win || win.isDestroyed()) return;
  try {
    const maximized = win.isMaximized();
    const bounds = win.getNormalBounds();
    const state = { ...bounds, maximized };
    fs.mkdirSync(dataDir, { recursive: true });
    fs.writeFileSync(getWindowStatePath(dataDir), JSON.stringify(state, null, 2), 'utf8');
  } catch {
    // ignore
  }
}

function buildAppMenu() {
  const template = [
    {
      label: '编辑',
      submenu: [
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
        { role: 'cut', label: '剪切' },
        { role: 'copy', label: '复制' },
        { role: 'paste', label: '粘贴' },
        { role: 'selectAll', label: '全选' },
      ],
    },
    {
      label: '视图',
      submenu: [
        { role: 'reload', label: '刷新' },
        { role: 'forceReload', label: '强制刷新' },
        { role: 'toggleDevTools', label: '开发者工具' },
        { type: 'separator' },
        { role: 'resetZoom', label: '重置缩放' },
        { role: 'zoomIn', label: '放大' },
        { role: 'zoomOut', label: '缩小' },
        { type: 'separator' },
        { role: 'togglefullscreen', label: '全屏' },
      ],
    },
  ];
  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

function attachContextMenu(win) {
  win.webContents.on('context-menu', (_event, params) => {
    const items = [];
    if (params.isEditable) {
      items.push(
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
        { role: 'cut', label: '剪切' },
        { role: 'copy', label: '复制' },
        { role: 'paste', label: '粘贴' },
        { role: 'selectAll', label: '全选' }
      );
    } else if (params.selectionText && params.selectionText.trim()) {
      items.push({ role: 'copy', label: '复制' }, { role: 'selectAll', label: '全选' });
    }
    if (items.length) {
      Menu.buildFromTemplate(items).popup({ window: win });
    }
  });
}

async function createMainWindow() {
  const dataDir = resolveDataDir();

  serverInstance = await startServer({
    host: '127.0.0.1',
    port: 0, // ephemeral free port so it never collides with the Web version on 3842
    dataDir,
    publicDir: path.join(APP_ROOT, 'public'),
    nodeModulesDir: path.join(APP_ROOT, 'node_modules'),
  });

  const saved = loadWindowState(dataDir);
  const iconPath = path.join(APP_ROOT, 'build', 'icon.ico');
  const icon = fileExists(iconPath) ? nativeImage.createFromPath(iconPath) : undefined;

  mainWindow = new BrowserWindow({
    title: 'Local AI',
    width: saved.width,
    height: saved.height,
    ...(saved.x !== undefined && saved.y !== undefined ? { x: saved.x, y: saved.y } : {}),
    minWidth: 880,
    minHeight: 580,
    backgroundColor: '#0e0f12',
    autoHideMenuBar: true,
    show: false,
    icon,
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  buildAppMenu();
  attachContextMenu(mainWindow);

  // Open external links in default system browser
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url) && !url.startsWith(serverInstance.url)) {
      shell.openExternal(url);
      return { action: 'deny' };
    }
    return { action: 'allow' };
  });

  mainWindow.once('ready-to-show', () => {
    if (saved.maximized) mainWindow.maximize();
    mainWindow.show();
  });

  if (icon && !tray) {
    tray = new Tray(icon);
    tray.setToolTip('Local AI');
    const showWin = () => {
      if (!mainWindow || mainWindow.isDestroyed()) return;
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.show();
      mainWindow.focus();
    };
    tray.on('click', showWin);
    tray.on('double-click', showWin);
    tray.setContextMenu(
      Menu.buildFromTemplate([
        { label: '显示 Local AI', click: showWin },
        { type: 'separator' },
        {
          label: '退出 Local AI',
          click: () => {
            isQuitting = true;
            app.quit();
          },
        },
      ])
    );
  }

  mainWindow.on('close', (event) => {
    saveWindowState(dataDir, mainWindow);
    const activeCount = serverInstance?.getActiveStreamCount?.() || 0;
    if (!isQuitting && activeCount > 0) {
      event.preventDefault();
      mainWindow.hide();
      if (Notification.isSupported()) {
        new Notification({
          title: 'Local AI 仍在后台生成',
          body: '当前对话未中断，后台完成后会自动保存。点击右下角托盘图标可随时恢复窗口。',
        }).show();
      }
    }
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });

  await mainWindow.loadURL(serverInstance.url);
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.show();
      mainWindow.focus();
    }
  });

  app.whenReady().then(createMainWindow).catch((err) => {
    console.error('[electron] Failed to start Local AI:', err);
    app.quit();
  });

  app.on('window-all-closed', () => {
    if (isQuitting || (serverInstance?.getActiveStreamCount?.() || 0) === 0) {
      app.quit();
    }
  });

  app.on('before-quit', async () => {
    isQuitting = true;
    if (tray) {
      tray.destroy();
      tray = null;
    }
    if (serverInstance) {
      const s = serverInstance;
      serverInstance = null;
      await s.close().catch(() => {});
    }
  });
}
