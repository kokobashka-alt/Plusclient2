package wtf.onetap.render;

/** Drives one set of wings. The motion state machine calls these methods; tick runs once per game tick. */
public interface WingAnimator {
   void fastFlap();

   void flap();

   void tick();

   void dive();

   void rest();

   void fall();
}
