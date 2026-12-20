'use strict';
/*
 * 由 DocRenderer.kt 加载：把 docx/pptx 画成一页一张 JPEG 回传。
 * docx 走 docx-preview 排版 + html2canvas 光栅化，pptx 走 pptx-browser 直接画 canvas，
 * 两条都只读 layout 和自己画布，不依赖把 WebView 显示出来。
 */
const A = window.AndroidDoc;
const q = new URLSearchParams(location.search);
const KIND = q.get('kind') || 'docx';
const SRC = q.get('src') || '/doc.bin';
const MAX = parseInt(q.get('max') || '30', 10);
const FROM = parseInt(q.get('from') || '0', 10);
const TO = parseInt(q.get('to') || '0', 10);
const DOC_SCALE = parseFloat(q.get('scale') || '2');
const PPT_W = parseInt(q.get('pptw') || '1280', 10);
// 单张工作表回传上限：再长对模型也没意义，而且会把消息撑爆。
const TEXT_CAP = parseInt(q.get('textcap') || '120000', 10);

function log(m) { try { A && A.log(String(m)); } catch (e) {} }
function fail(m) { log('fatal: ' + m); try { A && A.fail(String(m)); } catch (e) {} }
function stop() { try { return !!(A && A.shouldStop()); } catch (e) { return true; } }
function errText(e) { return (e && (e.message || e.stack)) ? String(e.message || e.stack).slice(0, 240) : String(e); }

/**
 * 缩到 64×64 数一下非白像素占比。库内部会把形状异常 console.warn 掉然后照常 resolve，
 * 于是「一张全白图」也能报成功；这里兜一道，宁可明说这页是空的，也不交白图给模型。
 */
function inkRatio(canvas) {
  const s = document.createElement('canvas');
  s.width = 64; s.height = 64;
  const x = s.getContext('2d');
  x.fillStyle = '#ffffff'; x.fillRect(0, 0, 64, 64);
  x.drawImage(canvas, 0, 0, 64, 64);
  const d = x.getImageData(0, 0, 64, 64).data;
  let n = 0;
  for (let i = 0; i < d.length; i += 4) if (d[i] < 245 || d[i + 1] < 245 || d[i + 2] < 245) n++;
  s.width = 0; s.height = 0;
  return n / 4096;
}

// 一次过 @JavascriptInterface 传整页 base64 会撞 binder 1MB 上限（图片密的页能有几百 KB），
// 所以切块传，最后一块再让原生拼起来解码。
const CHUNK = 128000;

function send(i, canvas) {
  let ratio = -1;
  try { ratio = inkRatio(canvas); } catch (e) { log('第' + (i + 1) + '页空白检测跳过：' + errText(e)); }
  if (ratio >= 0 && ratio < 0.001) {
    log('第' + (i + 1) + '页几乎全白（着墨 ' + (ratio * 100).toFixed(2) + '%），按失败处理');
    canvas.width = 0; canvas.height = 0;
    try { A.pageErr(i, '这页几乎全白，可能是排版库把异常吞了'); } catch (e) {}
    return false;
  }
  let url = '';
  try { url = canvas.toDataURL('image/jpeg', 0.92); } catch (e) { fail('画布导出失败（第' + (i + 1) + '页）：' + errText(e)); return false; }
  const b64 = url.indexOf(',') >= 0 ? url.slice(url.indexOf(',') + 1) : '';
  if (!b64) { try { A.pageErr(i, '画布导出是空的'); } catch (e) {} canvas.width = 0; canvas.height = 0; return false; }
  try {
    const total = Math.ceil(b64.length / CHUNK);
    for (let c = 0; c < total; c++) {
      A.pageChunk(i, b64.slice(c * CHUNK, (c + 1) * CHUNK), c === total - 1, canvas.width, canvas.height);
    }
  } catch (e) { fail('回传失败（第' + (i + 1) + '页）：' + errText(e)); return false; }
  canvas.width = 0; canvas.height = 0;
  return true;
}

/** JPEG 没有透明通道，先把画布铺到白底上，免得空背景变成全黑。 */
function onWhite(src) {
  const o = document.createElement('canvas');
  o.width = src.width; o.height = src.height;
  const x = o.getContext('2d');
  x.fillStyle = '#ffffff';
  x.fillRect(0, 0, o.width, o.height);
  x.drawImage(src, 0, 0);
  src.width = 0; src.height = 0;
  return o;
}

function finish(n, note) { try { A && A.done(n, note || ''); } catch (e) {} }

async function bootDocx(buf) {
  const box = document.getElementById('box');
  const t0 = Date.now();
  await window.docx.renderAsync(buf, box, null, {
    className: 'docx', inWrapper: true, breakPages: true,
    useBase64URL: true, ignoreLastRenderedPageBreak: true, experimental: true
  });
  // docx-preview 的图片是异步转 dataURL 的，不等解码完就截图，大的浮动图片会整张缺失。
  const imgs = Array.from(box.querySelectorAll('img'));
  // docx 里图片内容类型经常没声明，docx-preview 生成的是 data:application/octet-stream，
  // 浏览器能显示、但 html2canvas 画不出来（整张图空白）。按 base64 魔数把 MIME 纠回来。
  imgs.forEach(function (im) {
    var src = im.getAttribute('src') || '';
    var pre = 'data:application/octet-stream';
    if (src.indexOf(pre) !== 0) return;
    var head = src.substr(src.indexOf(';base64,') + 8, 12);
    var t = head.indexOf('/9j') === 0 ? 'image/jpeg'
      : head.indexOf('iVBOR') === 0 ? 'image/png'
      : head.indexOf('R0lGOD') === 0 ? 'image/gif'
      : head.indexOf('UklGR') === 0 ? 'image/webp' : 'image/png';
    im.src = 'data:' + t + src.substr(pre.length);
  });
  await Promise.all(imgs.map(function (im) {
    if (im.complete) return im.decode ? im.decode().catch(function () {}) : Promise.resolve();
    return new Promise(function (r) { im.onload = im.onerror = function () { r(); }; });
  }));
  log('docx 图片 ' + imgs.length + ' 张，加载完 ' + imgs.filter(function (i) { return i.naturalWidth > 0; }).length + ' 张');
  imgs.slice(0, 8).forEach(function (im, i) {
    log('  图' + (i + 1) + ' ' + im.naturalWidth + 'x' + im.naturalHeight + ' 显示 ' + im.clientWidth + 'x' + im.clientHeight + ' top=' + Math.round(im.getBoundingClientRect().top) + ' src=' + String(im.src).slice(0, 40));
  });
  const pages = Array.from(box.querySelectorAll('section.docx'));
  log('docx 排版 ' + pages.length + ' 节，耗时 ' + (Date.now() - t0) + 'ms');
  if (!pages.length) return fail('这份 docx 渲染出 0 页（可能不是有效的 Word 文档）');
  // 很多 Word 文件没有存分页信息（docx-preview 只按显式分页符切节），整篇会排成一节长纸。
  // 这里按 A4 纸高把长节再切成「一页一张图」，切点对齐到段落/表格行底边，尽量不切断一行字。
  let ok = 0, pageNo = 0;
  for (let s = 0; s < pages.length; s++) {
    if (pageNo >= MAX || stop()) break;
    const sec = pages[s];
    let slices = null;
    try { slices = sectionSlices(sec); } catch (e) { log('切页测量失败：' + errText(e)); }
    if (!slices) {
      if (!(await shootDoc(sec, pageNo))) { pageNo++; continue; }
      ok++; pageNo++;
      continue;
    }
    // 把这一节改成绝对定位、塞进一个固定高的裁切框，逐段平移截取，避免一次光栅化超长画布。
    const holder = document.createElement('div');
    const w = sec.offsetWidth;
    holder.style.cssText = 'position:relative;overflow:hidden;background:#fff;width:' + w + 'px';
    box.appendChild(holder);
    sec.style.position = 'absolute';
    sec.style.left = '0';
    sec.style.top = '0';
    sec.style.margin = '0';
    holder.appendChild(sec);
    for (let i = 0; i < slices.cuts.length - 1 && pageNo < MAX; i++) {
      if (stop()) break;
      const h = slices.cuts[i + 1] - slices.cuts[i];
      holder.style.height = h + 'px';
      sec.style.top = (-slices.cuts[i]) + 'px';
      if (await shootDoc(holder, pageNo)) ok++;
      pageNo++;
    }
    log('第 ' + (s + 1) + ' 节高 ' + Math.round(sec.offsetHeight) + 'px → 切成 ' +
        (slices.cuts.length - 1) + ' 页（每页高 ' + slices.pageH + 'px）');
  }
  if (ok === 0) return fail('逐页截图全部失败，一张图都没出');
  finish(ok, '共出图 ' + ok + ' 页' + (pageNo >= MAX ? '，已达上限 ' + MAX + ' 页' : ''));
}

/** 一张画布截图并回传；成功返回 true。 */
async function shootDoc(el, pageNo) {
  const t = Date.now();
  try {
    const c = await window.html2canvas(el, {
      scale: DOC_SCALE, backgroundColor: '#ffffff', logging: false, useCORS: false
    });
    log('docx 第 ' + (pageNo + 1) + ' 页 ' + c.width + '×' + c.height + ' 耗时 ' + (Date.now() - t) + 'ms');
    return send(pageNo, onWhite(c));
  } catch (e) {
    try { A.pageErr(pageNo, errText(e)); } catch (_) {}
    return false;
  }
}

/**
 * 判断一节要不要按纸高切开。返回 {pageH, cuts}（cuts 是每页的起始高度，含末尾总高）或 null（本来就一页）。
 * 切点候选 = 每行文字的底边 + 图片/表格行的底边，保证不会把一行字横着切断；
 * 一页里一个字都放不下（超大图片）时才退回按整页高硬切。
 */
function sectionSlices(sec) {
  const h = sec.offsetHeight;
  const w = sec.offsetWidth;
  if (!h || !w) return null;
  const pageH = Math.round(w * 297 / 210);
  if (h <= pageH * 1.03) return null;
  const top = sec.getBoundingClientRect().top;
  const units = [];
  // 文本行：Range.getClientRects() 一行一个矩形，取底边当切点
  try {
    const walker = document.createTreeWalker(sec, NodeFilter.SHOW_TEXT);
    const range = document.createRange();
    let node;
    while ((node = walker.nextNode())) {
      if (!node.nodeValue || !/\S/.test(node.nodeValue)) continue;
      range.selectNodeContents(node);
      const rects = range.getClientRects();
      for (let k = 0; k < rects.length; k++) {
        if (rects[k].height > 0) units.push(rects[k].bottom - top);
      }
    }
  } catch (e) { log('取文字行底边失败：' + errText(e)); }
  // 图片和表格行
  sec.querySelectorAll('img,tr,table').forEach(function (el) {
    const r = el.getBoundingClientRect();
    if (r.height > 0) units.push(r.bottom - top);
  });
  units.sort(function (a, b) { return a - b; });
  const cuts = [0];
  let at = 0;
  while (at + pageH < h - pageH * 0.12) {
    const target = at + pageH;
    let best = 0;
    for (let i = 0; i < units.length; i++) {
      const b = units[i];
      if (b > target) break;
      if (b > at + pageH * 0.3) best = b;
    }
    const next = best || target;
    cuts.push(next);
    at = next;
  }
  cuts.push(h);
  return { pageH: pageH, cuts: cuts };
}

async function bootPptx(buf) {
  const r = new window.PptxLib.PptxRenderer();
  const t0 = Date.now();
  await r.load(buf, function (p, m) { log('pptx 载入 ' + Math.round((p || 0) * 100) + '% ' + (m || '')); });
  const total = r.slideCount || 0;
  const sz = r.slideSize || {};
  log('pptx 共 ' + total + ' 页，幻灯片尺寸 ' + sz.cx + '×' + sz.cy + '，载入耗时 ' + (Date.now() - t0) + 'ms');
  if (!total) return fail('这份 pptx 里没有幻灯片');
  const n = Math.min(total, MAX);
  const cv = document.createElement('canvas');
  let ok = 0;
  for (let i = 0; i < n; i++) {
    if (stop()) break;
    const t = Date.now();
    try {
      await r.renderSlide(i, cv, PPT_W);
      const c = onWhite(cv);
      log('pptx 第 ' + (i + 1) + ' 页 ' + c.width + '×' + c.height + ' 耗时 ' + (Date.now() - t) + 'ms');
      if (send(i, c)) ok++;
    } catch (e) {
      try { A.pageErr(i, errText(e)); } catch (_) {}
    }
  }
  try { r.destroy(); } catch (e) {}
  if (ok === 0) return fail('逐页渲染全部失败，一张图都没出');
  finish(ok, '共 ' + total + ' 页' + (total > n ? '，只取前 ' + n + ' 页' : '') + '，出图 ' + ok + ' 页');
}

async function bootXls(buf) {
  const wb = window.XLSX.read(new Uint8Array(buf), { type: 'array', cellDates: true });
  const names = wb.SheetNames || [];
  log('表格共 ' + names.length + ' 个工作表');
  if (!names.length) return fail('这份表格文件里没有任何工作表（可能不是真的 .xls）');
  const n = Math.min(names.length, MAX);
  let ok = 0;
  for (let i = 0; i < n; i++) {
    if (stop()) return finish(ok, '已停止');
    const t0 = Date.now();
    let csv = '';
    try { csv = window.XLSX.utils.sheet_to_csv(wb.Sheets[names[i]], { blankrows: false }); }
    catch (e) { log('工作表 ' + names[i] + ' 读失败：' + errText(e)); try { A.textErr(i, errText(e)); } catch (_) {} continue; }
    if (!csv.trim()) { try { A.textErr(i, '这张表是空的'); } catch (_) {} continue; }
    let body = '【工作表】' + names[i] + '\n' + csv;
    if (body.length > TEXT_CAP) body = body.slice(0, TEXT_CAP) + '\n…（这张表太长，截到 ' + TEXT_CAP + ' 字）';
    const total = Math.max(1, Math.ceil(body.length / CHUNK));
    try {
      for (let c = 0; c < total; c++) A.textChunk(i, body.slice(c * CHUNK, (c + 1) * CHUNK), c === total - 1);
    } catch (e) { fail('回传失败（第' + (i + 1) + '个工作表）：' + errText(e)); return false; }
    log('工作表 ' + names[i] + ' 出字 ' + body.length + ' 耗时 ' + (Date.now() - t0) + 'ms');
    ok++;
  }
  if (!ok) return fail('一张表都没读出内容');
  finish(ok, '共 ' + names.length + ' 个工作表' + (names.length > n ? '，只取前 ' + n + ' 个' : '') + '，读出 ' + ok + ' 个');
}

/**
 * 用户定的硬标准：**位置可以不准，字不许被切一半**。原生侧已经把形状框/文本框/表格单元格
 * 都改成不裁字了，但页面框自己还得裁（不然出图高度不对），所以截图前按**实测溢出**缩字：
 * 用矩形比出溢出多少像素（`overflow:visible` 之后 scrollHeight 不再报溢出），
 * 单个文本框溢出就缩这个框，整页溢出就缩整页；最多 8 轮、字号下限 5px。
 */
function overflowPx(el) {
  const r = el.getBoundingClientRect();
  let over = 0;
  el.querySelectorAll('*').forEach(function (ch) {
    const b = ch.getBoundingClientRect();
    if (!b.height && !b.width) return;
    over = Math.max(over, b.bottom - r.bottom, b.right - r.right, r.top - b.top, r.left - b.left);
  });
  return over;
}

function shrinkWithin(el, limitPx) {
  let rounds = 0;
  for (let round = 0; round < 8; round++) {
    if (overflowPx(el) <= limitPx) break;
    let touched = false;
    el.querySelectorAll('span,sup,sub,div,td').forEach(function (n) {
      const fs = parseFloat(n.style.fontSize);
      if (!(fs > 5)) return;
      n.style.fontSize = Math.max(5, fs * 0.9) + 'px';
      touched = true;
    });
    if (!touched) break;
    rounds++;
  }
  return rounds;
}

function fitBoxes(box) {
  let shrunk = 0;
  box.querySelectorAll('.tx').forEach(function (tx) { if (shrinkWithin(tx, 1)) shrunk++; });
  box.querySelectorAll('.slide').forEach(function (sl) { if (shrinkWithin(sl, 2)) shrunk++; });
  return shrunk;
}

/**
 * 老式 .ppt 走这条：原生侧（PptHtml）已经把版面算成 HTML 了，这里只负责逐页截图。
 * 每页宽 ≤900、高 ≤1600，正好落在 index.html 的视口里，不用动 viewport。
 */
async function bootSlides(html) {
  const box = document.getElementById('box');
  const t0 = Date.now();
  box.innerHTML = html;
  const fitted = fitBoxes(box);
  const pages = box.querySelectorAll('.slide');
  log('ppt 自绘排版 ' + pages.length + ' 页，缩字 ' + fitted + ' 处，耗时 ' + (Date.now() - t0) + 'ms');
  if (!pages.length) return fail('这份 .ppt 排出来 0 页（记录树里没找到幻灯片）');
  const n = Math.min(pages.length, TO > 0 ? TO : MAX);
  if (FROM >= n) return finish(0, '');
  let ok = 0;
  for (let i = FROM; i < n; i++) {
    if (stop()) return finish(ok, '已停止');
    const t = Date.now();
    try {
      const c = await window.html2canvas(pages[i], {
        scale: DOC_SCALE, backgroundColor: '#ffffff', logging: false, useCORS: false
      });
      log('ppt 第 ' + (i + 1) + ' 页 ' + c.width + '×' + c.height + ' 耗时 ' + (Date.now() - t) + 'ms');
      if (send(i, c)) ok++;
    } catch (e) {
      try { A.pageErr(i, errText(e)); } catch (_) {}
    }
  }
  if (ok === 0) return fail('逐页截图全部失败，一张图都没出');
  finish(ok, '共 ' + pages.length + ' 页' + (pages.length > n ? '，只取前 ' + n + ' 页' : '') + '，出图 ' + ok + ' 页');
}

async function main() {
  const de = document.documentElement;
  log('页面就绪 kind=' + KIND + ' 视口=' + de.clientWidth + '×' + de.clientHeight +
      ' 内容高=' + de.scrollHeight + ' dpr=' + window.devicePixelRatio);
  if (!de.clientWidth) return fail('WebView 没拿到布局宽度（视口 0），渲染不了');
  let buf;
  try {
    const res = await fetch(SRC);
    if (!res.ok) throw new Error('HTTP ' + res.status);
    buf = await res.arrayBuffer();
  } catch (e) { return fail('取文档字节失败：' + errText(e)); }
  if (KIND === 'slides') {
    try { await bootSlides(new TextDecoder('utf-8').decode(buf)); }
    catch (e) { fail('ppt 自绘排版失败：' + errText(e)); }
    return;
  }
  if (!buf || buf.byteLength < 44) return fail('文档字节太少（' + (buf ? buf.byteLength : 0) + '），不像 docx/pptx/xls');
  log('文档 ' + buf.byteLength + ' 字节');
  try {
    if (KIND === 'pptx') await bootPptx(buf);
    else if (KIND === 'xls' || KIND === 'xlsx') await bootXls(buf);
    else await bootDocx(buf);
  } catch (e) { fail(KIND + ' 渲染失败：' + errText(e)); }
}

window.onerror = function (m, s, l) { fail('脚本出错：' + m + ' @' + s + ':' + l); };
main();
