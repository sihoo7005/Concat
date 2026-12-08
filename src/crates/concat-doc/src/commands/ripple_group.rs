//! Group ripple is intentionally independent from the legacy main-lane linkage.
use crate::id::TypedId;
use crate::model::{Content, ItemId, LaneId, MediaId, SequenceId,Speed,MediaKind,TimeMap,TimePoint,TimeCurve};
use crate::time::{Tick,TickDur,TickLen,rescale};
use super::{Ed,Edge,CommandError,MIN_LEN,refuse};
use super::place::lanes;
use super::speed::{window_limits,map_of,map_mut,source_at,remap_keys};

// One monotone timeline transformation, shared by all lanes in the group.
fn warped(t:Tick,start:Tick,old_end:Tick,new_end:Tick)->Option<Tick>{
    if t<=start {Some(t)}
    else if t>=old_end {t.checked_add(new_end-old_end)}
    else {start.checked_add(TickDur::new(rescale((t-start).get(),(new_end-start).get(),(old_end-start).get())?))}
}
fn retime_error()->CommandError{CommandError::Refused("Group speed change exceeds the supported time range".into())}

// Prefer an exact constant rate if its reduced ratio fits the native Speed type.
// Otherwise keep the exact endpoints as a piecewise-linear map.
fn exact_speed(span:i64,duration:i64)->Option<Speed>{
    if duration<=0||span==0{return None;}
    let (mut a,mut b)=(span.unsigned_abs(),duration as u64);
    while b!=0{let r=a%b;a=b;b=r;}
    let speed=Speed::new(i32::try_from(i128::from(span)/i128::from(a)).ok()?,
        u32::try_from(duration as u64/a).ok()?)?;
    speed.is_allowed().then_some(speed)
}
fn group_name(name:&str)->Result<String,CommandError>{
    let name=name.trim();
    if name.chars().count()>40 || name.chars().any(char::is_control) {return refuse("Use a ripple group name of at most 40 characters");}
    Ok(name.to_owned())
}
impl Ed<'_> {
    pub(crate) fn set_ripple_group(&mut self,lane:LaneId,name:&str)->Result<(),CommandError>{
        self.sequence_of(lane)?;
        let name=group_name(name)?;
        self.d.lanes.update(lane,|l|l.ripple_group=name)?;
        Ok(())
    }
    pub(crate) fn rename_ripple_group(&mut self,sequence:SequenceId,from:&str,to:&str)->Result<(),CommandError>{
        let from=group_name(from)?;let to=group_name(to)?;
        if from.is_empty(){return refuse("Choose an existing group");}
        let members:Vec<_>=lanes(self.d,sequence).into_iter().filter(|l|self.d.lanes.get(*l).is_some_and(|x|x.ripple_group==from)).collect();
        if members.is_empty(){return refuse("Unknown ripple group");}
        for lane in members {self.set_ripple_group(lane,&to)?;}
        Ok(())
    }
    fn ripple_members(&self,lane:LaneId)->Result<Vec<LaneId>,CommandError>{
        let sequence=self.sequence_of(lane)?;
        if !self.d.sequences.get(sequence).is_some_and(|s|s.ripple_mode){return refuse("Enable group ripple mode first");}
        let group=&self.d.lanes.get(lane).unwrap().ripple_group;
        Ok(lanes(self.d,sequence).into_iter().filter(|l|*l==lane||(!group.is_empty()&&self.d.lanes.get(*l).is_some_and(|x|&x.ripple_group==group))).collect())
    }
    // Refuse unsupported dependencies, rather than move or detach clips outside the group.
    fn check_ripple_item(&self,id:ItemId)->Result<(),CommandError>{
        let i=self.item(id)?;
        if self.d.lanes.get(i.lane).is_some_and(|l|l.locked){return refuse("Ripple would change a locked track");}
        if i.is_transition()||i.cut_in.is_some()||i.link.is_some()||self.d.items.index().tied_to(id).next().is_some(){return refuse("Ripple cannot change linked clips or transitions; detach them first");}
        Ok(())
    }
    fn ripple_split(&mut self,id:ItemId,at:Tick)->Result<ItemId,CommandError>{
        self.check_ripple_item(id)?;
        let i=self.item(id)?;
        if matches!(i.content,Content::Title(_)) || self.d.lanes.get(i.lane).is_some_and(|l|l.captions.is_some()){
            return refuse("Ripple crosses a caption or title; split it manually first");
        }
        self.split_one(id,at,MIN_LEN.dur())?.ok_or_else(||CommandError::Refused("Ripple boundary would make a clip too short".into()))
    }
    fn ripple_move(&mut self,id:ItemId,by:TickDur)->Result<(),CommandError>{
        self.check_ripple_item(id)?;
        let i=self.item(id)?;
        let start=i.start.checked_add(by).filter(|t|*t>=Tick::ZERO).ok_or_else(||CommandError::Refused("Ripple time out of range".into()))?;
        start.checked_add(i.len).ok_or_else(||CommandError::Refused("Ripple time out of range".into()))?;
        self.update(id,|i|i.start=start)
    }
    // Open a gap on every participating lane, splitting only non-text items
    // that straddle its beginning. The edited clip can be excluded.
    fn open_group_gap(&mut self,members:&[LaneId],at:Tick,by:TickDur,except:Option<ItemId>)->Result<(),CommandError>{
        for lane in members {
            let items:Vec<_>=self.d.items.index().on_lane(*lane).collect();
            for (id,start,end) in items {
                if Some(id)==except||end<=at{continue;}
                if start>=at {self.ripple_move(id,by)?;}
                else {let tail=self.ripple_split(id,at)?;self.ripple_move(tail,by)?;}
            }
        }
        Ok(())
    }
    // Remove precisely the interval on participating lanes, preserving the
    // source windows outside it. Any refusal discards the entire document draft.
    fn close_group_gap(&mut self,members:&[LaneId],a:Tick,b:Tick,except:Option<ItemId>)->Result<(),CommandError>{
        let by=a-b;
        for lane in members {
            let items:Vec<_>=self.d.items.index().on_lane(*lane).collect();
            for (id,start,end) in items {
                if Some(id)==except||end<=a{continue;}
                self.check_ripple_item(id)?;
                if start>=b {self.ripple_move(id,by)?;continue;}
                let middle=if start<a {self.ripple_split(id,a)?}else{id};
                if end>b {let tail=self.ripple_split(middle,b)?;self.ripple_move(tail,by)?;}
                self.take_out(middle)?;
            }
        }
        Ok(())
    }
    // Move only the time span selected by the user, not every later clip.
    // Cross-lane moves are allowed only within the same explicit group.
    pub(crate) fn group_ripple_move(&mut self,id:ItemId,dest:LaneId,start:Tick)->Result<(),CommandError>{
        let item=self.item(id)?;let members=self.ripple_members(item.lane)?;
        self.check_ripple_item(id)?;
        if !members.contains(&dest){return refuse("Move within the ripple group, or turn Ripple off");}
        if self.d.lanes.get(dest).is_some_and(|l|l.locked){return refuse("Track is locked");}
        if start<Tick::ZERO{return refuse("Ripple time out of range");}
        let by=start-item.start;
        if by==TickDur::ZERO&&dest==item.lane{return Ok(());}
        let end=item.start+item.len;
        let mut moved=vec![id];
        for lane in members {
            if lane==item.lane{continue;}
            let spans:Vec<_>=self.d.items.index().on_lane(lane).filter(|(_,a,b)|*a<end&&*b>item.start).collect();
            for (other,a,b) in spans {
                self.check_ripple_item(other)?;
                let mut middle=other;
                if a<item.start{middle=self.ripple_split(other,item.start)?;}
                if b>end{self.ripple_split(middle,end)?;}
                moved.push(middle);
            }
        }
        for other in moved {self.ripple_move(other,by)?;}
        self.update(id,|i|i.lane=dest)?;
        // The document's overlap and lock checks refuse the entire transaction.
        Ok(())
    }
    pub(crate) fn group_ripple_speed(&mut self,id:ItemId,speed:Speed)->Result<(),CommandError>{
        self.check_ripple_item(id)?;
        self.ripple_members(self.item(id)?.lane)?;
        self.set_speed_inner(id,speed,false,true)
    }
    pub(crate) fn group_retime_gap(&mut self,id:ItemId,lane:LaneId,start:Tick,old_end:Tick,new_end:Tick)->Result<(),CommandError>{
        let members=self.ripple_members(lane)?;
        let by=new_end-old_end;
        if by==TickDur::ZERO{return Ok(());}
        if old_end<=start||new_end<=start{return Err(retime_error());}
        for lane in members {
            // Capture original intervals before updating any clip on this lane.
            let items:Vec<_>=self.d.items.index().on_lane(lane).collect();
            for (other,a,b) in items {
                if other==id||b<=start{continue;}
                if a>=old_end{self.ripple_move(other,by)?;continue;}
                self.check_ripple_item(other)?;
                let item=self.item(other)?;
                let new_start=warped(a,start,old_end,new_end).ok_or_else(retime_error)?;
                let new_tail=warped(b,start,old_end,new_end).ok_or_else(retime_error)?;
                let len=(new_tail-new_start).to_len().ok_or_else(retime_error)?;
                if len<MIN_LEN.min(item.len){return refuse("Group speed change would make a clip too short");}
                let static_content=matches!(&item.content,Content::Title(_)|Content::Shape(_)|Content::Layer|Content::SoundLayer)
                    ||matches!(&item.content,Content::Media(c) if self.d.media.get(c.media).is_some_and(|m|m.kind==MediaKind::Image));
                let map=if static_content{None}else{
                    let map=map_of(&item).ok_or_else(||CommandError::Refused("Unsupported grouped clip".into()))?;
                    match map {
                        TimeMap::Linear{..}=>{},
                        TimeMap::Keyed{rest,..} if rest.iter().all(|(curve,_)|matches!(curve,TimeCurve::Linear))=>{},
                        _=>return refuse("Grouped clip has a nonlinear speed curve; flatten the curve first"),
                    }
                    // A boundary crossing gets a piecewise time map, never a new clip.
                    // Every source position at the interval boundaries is exact.
                    let mut positions=vec![a];
                    for boundary in [start,old_end]{if boundary>a&&boundary<b{positions.push(boundary);}}
                    positions.push(b);
                    for key in map.points(){
                        if let Some(t)=key.at.checked_since(item.offset).and_then(|d|a.checked_add(d)){
                            if t>a&&t<b{positions.push(t);}
                        }
                    }
                    positions.sort_unstable();positions.dedup();
                    let mut points=Vec::new();
                    for t in positions{
                        let old_at=item.offset.checked_add(t-a).ok_or_else(retime_error)?;
                        let new_t=warped(t,start,old_end,new_end).ok_or_else(retime_error)?;
                        let new_at=item.offset.checked_add(new_t-new_start).ok_or_else(retime_error)?;
                        points.push(TimePoint{at:new_at,source:source_at(map,old_at).ok_or_else(retime_error)?});
                    }
                    for pair in points.windows(2){
                        let d=(pair[1].at-pair[0].at).get();let n=(pair[1].source-pair[0].source).get().unsigned_abs() as i128;
                        if d<=0||n*16<i128::from(d)||n>i128::from(d)*16{
                            return refuse("Grouped media speed would exceed 0.0625x to 16x");
                        }
                    }
                    let first=points[0];
                    let linear=if points.len()==2 {
                        exact_speed((points[1].source-first.source).get(),len.get()).and_then(|speed|{
                            let src_in=first.source.checked_sub(speed.of(TickDur::new(first.at.get()))?)?;
                            let candidate=TimeMap::Linear{src_in,speed};
                            (source_at(&candidate,first.at)==Some(first.source)&&source_at(&candidate,points[1].at)==Some(points[1].source)).then_some(candidate)
                        })
                    }else{None};
                    Some(linear.unwrap_or_else(||TimeMap::Keyed{first,rest:points.into_iter().skip(1).map(|p|(TimeCurve::Linear,p)).collect(),drawn:None}))
                };
                // Preserve clip ID, text, style, source window, and keyframe values.
                // Remap each key by its original absolute timeline position.
                let failed=std::cell::Cell::new(false);
                self.update(other,|i|{
                    let offset=i.offset;
                    remap_keys(i,|k|{
                        let mapped=k.checked_since(offset).and_then(|d|a.checked_add(d))
                            .and_then(|t|warped(t,start,old_end,new_end))
                            .and_then(|t|t.checked_since(new_start))
                            .and_then(|d|offset.checked_add(d));
                        mapped.unwrap_or_else(||{failed.set(true);k})
                    });
                    if let Some(map)=map {if let Some(target)=map_mut(i){*target=map;}}
                    i.start=new_start;i.len=len;
                })?;
                if failed.get(){return Err(retime_error());}
            }
        }
        Ok(())
    }
    pub(crate) fn group_ripple_delete(&mut self,id:ItemId)->Result<(),CommandError>{
        let i=self.item(id)?;let members=self.ripple_members(i.lane)?;
        self.close_group_gap(&members,i.start,i.start+i.len,None)
    }
    pub(crate) fn group_ripple_insert(&mut self,media:MediaId,lane:LaneId,start:Tick)->Result<(),CommandError>{
        let members=self.ripple_members(lane)?;
        if start<Tick::ZERO || self.d.lanes.get(lane).is_some_and(|l|l.locked||l.captions.is_some()){
            return refuse("Choose an unlocked media track and a valid position");
        }
        let item=self.cut(media,lane,start)?;
        start.checked_add(item.len).ok_or_else(||CommandError::Refused("Ripple time out of range".into()))?;
        self.open_group_gap(&members,start,item.len.dur(),None)?;
        let id=self.insert_item(item)?;
        self.out.created=Some(id.any());self.out.selection=Some(vec![id]);
        Ok(())
    }
    pub(crate) fn group_ripple_trim(&mut self,id:ItemId,edge:Edge,delta:TickDur)->Result<(),CommandError>{
        let i=self.item(id)?;self.check_ripple_item(id)?;
        let members=self.ripple_members(i.lane)?;
        // Bound external delta so arithmetic cannot exceed the normal edit time span.
        if delta.display_seconds().abs()>86400.0{return refuse("Ripple trim exceeds one day");}
        let (low,high)=window_limits(self.d,&i);
        let end=i.start+i.len;let floor=MIN_LEN.min(i.len).dur();
        let change=match edge{
            Edge::Tail=>{let mut n=delta.max(floor-i.len.dur());if let Some(high)=high{n=n.min(high-(i.offset+i.len));}n},
            Edge::Head=>{let mut n=delta.min(i.len.dur()-floor);if let Some(low)=low{n=n.max(low-i.offset);} -n}
        };
        if change==TickDur::ZERO{return Ok(());}
        let len=(i.len.dur()+change).to_len().ok_or_else(||CommandError::Refused("Invalid trim length".into()))?;
        let offset=if matches!(edge,Edge::Head){i.offset.checked_sub(change).ok_or_else(||CommandError::Refused("Invalid source window".into()))?}else{i.offset};
        i.start.checked_add(len).ok_or_else(||CommandError::Refused("Ripple time out of range".into()))?;
        if change>TickDur::ZERO{
            let at=if matches!(edge,Edge::Head){i.start}else{end};
            self.open_group_gap(&members,at,change,Some(id))?;
        }else{
            let (a,b)=if matches!(edge,Edge::Head){(i.start,i.start-change)}else{(end+change,end)};
            self.close_group_gap(&members,a,b,Some(id))?;
        }
        self.update(id,|i|{i.len=len;i.offset=offset;})
    }
}
