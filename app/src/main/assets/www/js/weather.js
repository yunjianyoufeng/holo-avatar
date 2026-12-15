// Open-Meteo WMO codes. All configured cities use China Standard Time.
(function(){
  const el=id=>document.getElementById(id);
  let city, reading, error, timer, clock, backupError;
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
  function now(){
    return clock ? clock.base + performance.now() - clock.tick : Date.now();
  }
  function validData(r){
    return r && Number.isFinite(r.temperature) && r.temperature>=-90 && r.temperature<=65 &&
      Number.isFinite(r.time) && (Number.isInteger(r.code)||!!r.summary);
  }
  let lastReport;
  function publish(report){
    const bridge=window.HoloBridge;
    if(!bridge || !bridge.weatherForSpeech)return;
    const key=JSON.stringify(report);
    if(key===lastReport)return;
    try{bridge.weatherForSpeech(key);lastReport=key}catch(e){}
  }
  function render(){
    const t=now(), d=new Date(t+28800000);
    el('weather-date').textContent=(d.getUTCMonth()+1)+'月'+d.getUTCDate()+'日 周'+'日一二三四五六'[d.getUTCDay()];
    const age=reading?t-reading.time*1000:Infinity;
    const valid=age<7200000&&age>=-900000;
    const degrees=valid?Math.round(reading.temperature):null;
    const cached=!!(valid&&(error||reading.cached||age>2100000));
    el('temperature').textContent=(valid?degrees:'--')+'°C';
    const desc=valid?(reading.summary||label(reading.code)):(error||(reading?'时间异常':'更新中'));
    el('weather-detail').textContent=city+' · '+desc;
    el('weather-credit').textContent=valid?
      ((cached?'缓存 · ':'')+(reading.source||'Open-Meteo')):
      (backupError?'备用 · '+backupError:error?'稍后重试':'');
    if(!valid){publish({city,valid:false});return;}
    const at=new Date(reading.time*1000+28800000);
    const stamp=(at.getUTCMonth()+1)+'月'+at.getUTCDate()+'日'+at.getUTCHours()+'点'+('0'+at.getUTCMinutes()).slice(-2)+'分';
    publish({city,valid:true,degrees,desc,stamp,cached,time:reading.time});

  }
  function schedule(delay){
    clearInterval(timer);
    timer=setInterval(refresh,delay);
  }
  function refresh(){
    const bridge=window.HoloBridge;
    if(bridge&&bridge.requestWeather){
      try{bridge.requestWeather();return}catch(e){}
    }
    error=bridge?'调用失败':'仅设备可用';render();
  }
  window.Weather={
    start(name){
      lastReport=null;city=name||'济南';reading=null;error=backupError='';
      try{
        const old=JSON.parse(localStorage.getItem(key));
        if(validData(old)&&old.city===city)reading={...old,cached:true};
      }catch(e){}
      render();schedule(60000);refresh();
    },
    update(msg){
      if(msg.city!==city)return;
      error=backupError='';
      if(msg.failed||!validData(msg)){
        error=msg.reason||'暂无数据';backupError=msg.backupReason||'';
      }else{
        if(Number.isFinite(msg.serverTime))clock={base:msg.serverTime*1000,tick:performance.now()};
        const age=now()-msg.time*1000;
        if(age>=7200000||age< -900000){
          error='时间异常';
        }else{
          reading=msg;
          try{localStorage.setItem(key,JSON.stringify(msg))}catch(e){}
        }
      }
      render();schedule(error?60000:900000);
    }
  };
  setInterval(render,60000);
})();
