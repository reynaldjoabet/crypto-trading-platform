package trading.persistence

import cats.effect.*
import cats.syntax.all.*

import trading.domain.ids.UserId
import trading.domain.user.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait UserRepo[F[_]] {

  def find(id: UserId): F[Option[User]]
  def findBySubject(sub: String): F[Option[User]]

  /**
    * Stores the user, or returns the one that already has this `externalSubject`, unchanged. Two
    * first requests at once therefore get the same user.
    */
  def findOrCreate(u: User): F[User]

}

object UserRepo {

  import Codecs.*

  // email is citext, a type skunk doesn't know, so it is read as text.
  private val userColumns: Fragment[Void] =
    sql"""id, email::text, display_name, role, tier, kyc_status, external_subject,
          country_iso, created_at, updated_at"""

  private val selectById: Query[UserId, User] =
    sql"SELECT $userColumns FROM users WHERE id = $userIdC".query(userCodec)

  private val selectBySubject: Query[String, User] =
    sql"SELECT $userColumns FROM users WHERE external_subject = $text".query(userCodec)

  private val findOrInsertUser: Query[User, User] = {
    sql"""INSERT INTO users
            (id, email, display_name, role, tier, kyc_status, external_subject, country_iso,
             created_at, updated_at)
          VALUES ($userCodec)
          ON CONFLICT (external_subject) DO SELECT
          RETURNING $userColumns""".query(userCodec)
  }

  def fromSession[F[_]: Concurrent](pool: Resource[F, Session[F]]): UserRepo[F] = {
    new UserRepo[F] {
      def find(id: UserId): F[Option[User]] =
        pool.use(_.prepare(selectById).flatMap(_.option(id)))
      def findBySubject(sub: String): F[Option[User]] =
        pool.use(_.prepare(selectBySubject).flatMap(_.option(sub)))
      def findOrCreate(u: User): F[User] = {
        pool.use(_.prepare(findOrInsertUser).flatMap(_.unique(u))).recoverWith {
          // ON CONFLICT covers only external_subject. When two first requests of one user overlap,
          // the second can fail on the unique email instead; the first has committed by then. No
          // user with this subject means that the email belongs to someone else.
          case error @ SqlState.UniqueViolation(_) =>
            findBySubject(u.externalSubject).flatMap(_.liftTo[F](error))
        }
      }
    }
  }

}
