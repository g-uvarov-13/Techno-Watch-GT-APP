package app.chasovoy.neodiag;
/** Mandatory ordinary-session reads. No settings/history or transfer continuation is allowed. */
final class NeoServiceReadPlan {
 static final String[] STEPS={"activity_snapshot","current_dial_slot","current_dial_inventory","photo_capacity","photo_api","photo_geometry","watchface_layout","photo_dial_details","subscription_cleanup"};
 private int index; private boolean failed;
 String current(){return failed||index==STEPS.length?null:STEPS[index];}
 void completed(String key,boolean valid){if(failed)return;if(!valid||current()==null||!current().equals(key)){failed=true;return;}index++;}
 boolean ready(){return !failed&&index==STEPS.length;}
 boolean failed(){return failed;}
}
