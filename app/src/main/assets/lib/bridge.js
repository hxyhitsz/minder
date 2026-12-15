/* AudioAgent 视图用的桥接脚本（可选引入）：
 *   <script src="file:///android_asset/lib/bridge.js"></script>
 * 之后可以直接：
 *   const t = AudioAgent.call('summary.today');
 *   const days = AudioAgent.call('ledger.daily', {days: 7});
 * 所有调用同步返回已解析的对象；失败时返回 {ok:false,error:'...'}。
 */
(function () {
  function call(method, args) {
    try {
      var raw = window.__AudioAgent.call(String(method), JSON.stringify(args || {}));
      var obj = JSON.parse(raw);
      return obj && obj.ok ? obj.data : (obj || { ok: false, error: 'bad response' });
    } catch (e) {
      return { ok: false, error: String(e) };
    }
  }
  window.AudioAgent = { call: call, api: 1 };
})();
