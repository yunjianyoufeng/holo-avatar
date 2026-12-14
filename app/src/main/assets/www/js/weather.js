// Open-Meteo WMO codes. All configured cities use China Standard Time.
(function(){
  const el=id=>document.getElementById(id);
  let city, reading, failed=false, timer;
  const key='a1Weather';
  function label(n){
    if(n===0)return '晴';
    if(n===1)return '晴间少云';
    if(n===2)return '多云';
    if(n===3)return '阴';
    if([45,48].includes(n))return '雾';
    if([51,53,55].includes(n))return '毛毛雨';
    if([56,57,66,67].includes(n))return '冻雨';
    if([61,63,65].includes(n))return ['小雨','中雨','大雨'][(n-61)/2];
    if([71,73,75,77].includes(n))return '雪';
    if([80,81,82].includes(n))return '阵雨';
    if([85,86].includes(n))return '阵雪';
    if([95,96,99].includes(n))return '雷雨';
    return '天气未知';
  }
  function render(){
    const d=new Date(Date.now()+28800000);
    el('weather-date').textContent=(d.getUTCMonth()+1)+'月'+d.getUTCDate()+'日 周'+'日一二三四五六'[d.getUTCDay()];
    const age=reading?Date.now()-reading.time*1000:Infinity;
    const valid=age<7200000&&age>=-900000;
    el('temperature').textContent=(valid?Math.round(reading.temperature):'--')+'°C';
    el('weather-detail').textContent=city+' · '+(valid?label(reading.code):failed||reading?'暂无数据':'更新中');
    el('weather-credit').textContent=(valid&&(failed||age>2100000)?'缓存 · ':'')+'Open-Meteo';
  }
  function refresh(){
    const bridge=window.HoloBridge;
    if(bridge&&bridge.requestWeather)bridge.requestWeather();
    else {failed=true;render()}
  }
  window.Weather={
    start(name){
      city=name||'济南';reading=null;failed=false;
      try{const old=JSON.parse(localStorage.getItem(key));if(old&&old.city===city)reading=old}catch(e){}
      render();refresh();clearInterval(timer);timer=setInterval(refresh,900000);
    },
    update(msg){
      if(msg.city!==city)return;
      failed=!!msg.failed||!Number.isFinite(msg.temperature)||!Number.isFinite(msg.time)||!Number.isInteger(msg.code);
      if(!failed){reading=msg;try{localStorage.setItem(key,JSON.stringify(msg))}catch(e){}}
      render();
    }
  };
  setInterval(render,60000);
})();
