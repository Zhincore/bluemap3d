# v1.1.0

## NEW

- copycats on contraptions and trains are drawn in the material they are skinned in, with the right shape. before, create's copycat panels and steps did not draw at all.
- copycats+ copycats are drawn too if you have it installed: slabs, stairs, beams, boards, bytes, layers and the rest. blocks with several materials show each part in its own material.
- copycat slopes, vertical slopes and slope layers draw as real slopes, not staircases, with the material's texture on the ramp.
- copycat fluid pipes draw as a core with arms, and glass pipes as their open frame.
- copycat cogwheels draw with teeth and a shaft in its own material, and the copycat shaft draws too.
- copycat cogwheels and shafts turn on sable ships at the speed of their network.
- an unskinned copycat draws with the copycat frame texture, like it does in game.
- copycats on sable ships are drawn as well when this addon is installed alongside bluemap: aeronautics.
- windmills and other bearing contraptions turn smoothly on the map, at the same speed as their bearing cap.
- water wheels and large water wheels are drawn, in the wood they are made of, turning at their real speed.
- contraptions stay on the map when their chunk unloads; windmills and other bearings keep turning at their last speed. they are saved in bluemap's data folder (bluemap3d/cache), along with bearing caps and station flags, so they are back right after a restart. this is not part of world backups: after restoring a backup, a contraption that differs may show its old state until its chunk loads.

## CHANGED

- carriages are meshed again once after updating, so existing trains pick up their copycats.

## FIXED

- copycats+ blocks no longer show up as plain grey cubes.

## REMOVED

- none.
